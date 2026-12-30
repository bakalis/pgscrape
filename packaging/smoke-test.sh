#!/usr/bin/env bash
# Runs docs/SMOKE-TEST.md: packaging/smoke-test.sh jar|image [PostgreSQL version]
# Needs Docker and expect. For the JAR also Java 25 (JAVA_HOME or PATH), and the PostgreSQL client
# tools on the PATH or in PGSCRAPE_PG_BIN. Makes one temporary database server and removes it.
set -euo pipefail
form=${1:?jar or image}
postgres=${2:-17}
root=$(cd "$(dirname "$0")/.." && pwd)
version=$(sed -n 's|^  <version>\(.*\)</version>$|\1|p' "$root/pom.xml")
password=typed-by-hand-4711

work=$(mktemp -d)
network=
server=
clean_up() {
  [ -z "$server" ] || docker rm --force --volumes "$server" > /dev/null
  [ -z "$network" ] || docker network rm "$network" > /dev/null
  rm -rf "$work"
}
trap clean_up EXIT
cd "$work"

name="pgscrape-smoke-$$"
docker network create "$name" > /dev/null
network=$name
docker run --detach --name "$name" --network "$name" --publish 127.0.0.1::5432 \
  --env "POSTGRES_PASSWORD=$password" "postgres:$postgres-alpine" > /dev/null
server=$name

case "$form" in
  jar)
    java=${JAVA_HOME:+$JAVA_HOME/bin/}java
    pgscrape=("$java" -jar "$root/target/pgscrape-$version-all.jar")
    address=$(docker port "$server" 5432 | head -1)
    ;;
  image)
    # As the caller, so that the files belong to them, also on Linux.
    pgscrape=(docker run --rm --interactive --network "$network" --user "$(id -u):$(id -g)"
      --volume "$work:/work" --env PGSCRAPE_SOURCE_PASSWORD --env PGSCRAPE_BASELINE_PASSWORD
      --env PGSCRAPE_TARGET_PASSWORD --env JAVA_TOOL_OPTIONS "pgscrape:$version")
    address=$server:5432
    ;;
  *) echo "jar or image" >&2; exit 2 ;;
esac

sql() { docker exec -i "$server" psql -h 127.0.0.1 -U postgres -XqAt -v ON_ERROR_STOP=1 "$@"; }
export PGPASSWORD=
for _ in $(seq 100); do
  if docker exec "$server" pg_isready -q -h 127.0.0.1; then break; fi
  sleep 0.3
done

step=0
fail() {
  echo "FAILED at step $step: $*" >&2
  sed 's/^/  | /' "$work/log" >&2 || true
  exit 1
}
# run <expected code> <arguments>: everything it prints goes to the file log
run() {
  local expected=$1 code=0
  shift
  "${pgscrape[@]}" "$@" > log 2>&1 < /dev/null || code=$?
  [ "$code" = "$expected" ] || fail "'$*' returned $code, not $expected"
}
shows() { grep -qF -- "$1" "${2:-log}" || fail "no '$1' in ${2:-log}"; }
shows_not() { ! grep -qF -- "$1" "${2:-log}" || fail "'$1' is in ${2:-log}"; }
same() { [ "$1" = "$2" ] || fail "'$1' is not '$2'"; }
begin() { step=$1; echo "$1. $2"; }
# types <question> <answer> <arguments>: at a terminal, while the process list is recorded
types() {
  local question=$1 answer=$2 command=("${pgscrape[@]}")
  shift 2
  if [ "$form" = image ]; then
    command=(docker run --tty "${pgscrape[@]:2}")
  fi
  (while [ ! -e stop ]; do
    ps -axww -o args 2> /dev/null || ps -ef
    docker ps --quiet --filter "ancestor=pgscrape:$version" | while read -r id; do
      docker top "$id" -ef 2> /dev/null || true
    done
  done > processes) &
  local watcher=$! code=0
  QUESTION=$question ANSWER=$answer expect -f "$root/packaging/type.exp" \
    "${command[@]}" "$@" > log 2>&1 || code=$?
  touch stop
  wait "$watcher"
  rm stop
  [ "$code" = 0 ] || fail "'$*' at a terminal returned $code"
  shows "$question"
}

begin 0 "Two databases on PostgreSQL $postgres"
sql -c 'CREATE DATABASE a' -c 'CREATE DATABASE b' -c "CREATE ROLE alice SUPERUSER LOGIN PASSWORD '$password'"
sql -d a << 'SQL'
CREATE SCHEMA app;
CREATE TABLE app.config_rules (id int PRIMARY KEY, name text NOT NULL, amount int);
CREATE INDEX rules_name ON app.config_rules (name);
CREATE VIEW app.active_rules AS SELECT id, amount FROM app.config_rules WHERE amount > 0;
CREATE FUNCTION app.check_rule() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN new; END';
CREATE TRIGGER check_rule BEFORE UPDATE ON app.config_rules
  FOR EACH ROW EXECUTE FUNCTION app.check_rule();
INSERT INTO app.config_rules VALUES (1, 'one', 10), (2, 'two', 20), (3, 'three', 30);
SQL

begin 1 "--version"
run 0 --version
same "$(tail -1 log)" "pgscrape $version"

begin 2 "init"
run 0 init job.yaml
shows "allow_destructive" job.yaml
cat > job.yaml << YAML
version: 1
source: postgresql://$address/a
output:
  folder: ./out
select:
  schemas: [app]
data:
  tables: ['app.config_*']
include:
  veiws: true
  triggers: true
YAML

begin 3 "A misspelled setting"
run 2 inspect job.yaml
shows "veiws"
shows "10"
shows_not "assword"

begin 4 "inspect, with a typed password"
sed -i.bak 's/veiws/views/' job.yaml
types "Password for alice" "$password" inspect job.yaml --username alice
shows app.active_rules
shows check_rule
shows rules_name
shows_not "$password"
shows_not "$password" processes
shows java processes

begin 5 "export"
# pg_dump is quick, so the process list can miss it.
for _ in 1 2 3 4 5 6; do
  types "Password for alice" "$password" export job.yaml --username alice --force
  shows_not "$password"
  shows_not "$password" processes
  if grep -q pg_dump processes; then break; fi
done
shows pg_dump processes
shows "indexes" out/report.md
export PGSCRAPE_SOURCE_PASSWORD=$password PGSCRAPE_BASELINE_PASSWORD=$password \
  PGSCRAPE_TARGET_PASSWORD=$password

begin 6 "Load it with psql"
docker cp -q out "$server:/tmp/out"
sql -d b -f /tmp/out/run.sql > log 2>&1 || fail "psql"
same "$(sql -d b -c 'SELECT count(*) FROM app.active_rules')" 3

begin 7 "diff finds nothing"
cat >> job.yaml << YAML
  indexes: true
baseline: postgresql://$address/b
target: postgresql://$address/b
YAML
sql -d b -c 'CREATE INDEX rules_name ON app.config_rules (name)'
diff=(diff job.yaml -U alice --set output.folder=./diff --force)
run 0 "${diff[@]}"
shows "Nothing differs"

begin 8 "diff finds a changed row"
sql -d a -c "UPDATE app.config_rules SET amount = 21 WHERE id = 2"
run 0 "${diff[@]}"
shows "0 inserts, 1 update, 0 deletes" diff/report.md
shows "20" diff/report.md
shows "21" diff/report.md

begin 9 "apply asks, then verify"
apply=(apply job.yaml -U alice --set output.folder=./diff)
verify=(verify job.yaml -U alice)
run 2 "${apply[@]}"
types "$address/b" yes "${apply[@]}"
run 0 "${verify[@]}"

begin 10 "A deleted row is not allowed"
sql -d a -c 'DELETE FROM app.config_rules WHERE id = 3'
run 3 "${diff[@]}"
same "$(ls diff | xargs)" "manifest.json report.md"

begin 11 "It is if you say so"
run 0 "${diff[@]}" --set diff.allow_destructive=delete
shows "1 delete" diff/report.md

begin 12 "An edited target stops apply"
sql -d b -c "UPDATE app.config_rules SET name = 'edited' WHERE id = 3"
run 1 "${apply[@]}" --yes
same "$(sql -d b -c 'SELECT name FROM app.config_rules WHERE id = 3')" edited
sql -d b -c 'DELETE FROM app.config_rules WHERE id = 3'

begin 13 "A new column needs a lock"
sql -d a -c 'ALTER TABLE app.config_rules ADD note text' \
  -c 'CREATE INDEX rules_note ON app.config_rules (note)'
run 3 "${diff[@]}"
shows "diff.locks: brief"

begin 14 "The same, allowed"
run 0 "${diff[@]}" --set diff.locks=brief
run 0 "${apply[@]}" --yes
run 0 "${verify[@]}"
same "$(sql -d b -c "SELECT count(*) FROM pg_indexes WHERE indexname = 'rules_note'")" 1

begin 15 "A view and the type of its column"
sql -d a -c 'DROP VIEW app.active_rules' \
  -c 'ALTER TABLE app.config_rules ALTER amount TYPE smallint' \
  -c 'CREATE VIEW app.active_rules AS SELECT id, amount, note FROM app.config_rules WHERE amount > 5'
run 0 "${diff[@]}" --set diff.locks=any --set diff.allow_destructive=rewrite
run 0 "${apply[@]}" --yes
run 0 "${verify[@]}"

begin 16 "The same files on every system"
sql -d a << 'SQL'
CREATE SCHEMA "My App";
CREATE TABLE "My App"."Größe" (id int PRIMARY KEY, name text);
INSERT INTO "My App"."Größe" VALUES (1000000, 'ΑΒΓ');
CREATE FUNCTION "My App".lines() RETURNS text LANGUAGE sql AS E'SELECT 1::text ||\r\n2::text';
SQL
export=(export job.yaml -U alice --set "select.schemas=[app, My App]" --set "data.tables=['*.*']"
  --set include.functions=true)
run 0 "${export[@]}" --set output.folder=./ü1
export JAVA_TOOL_OPTIONS="-Dos.name='Windows 11' -Duser.language=ar -Duser.country=EG \
  -Dline.separator='"$'\r\n'"'"
run 0 inspect job.yaml -U alice --json
run 0 "${export[@]}" --set output.folder=./ü2
shows "Windows 11"
unset JAVA_TOOL_OPTIONS
for folder in ü1 ü2; do
  sed -i.bak -E '/"(created|folder|run\.sql|[0-9a-z_/%.]+\.sql)" :/d' "$folder/manifest.json"
  find "$folder" -name '*.sql' -exec sed -i.bak '/^\\\(un\)*restrict /d' {} +
  find "$folder" -name '*.bak' -delete
done
diff -r ü1 ü2 > log || fail "the files differ"
grep -rq 'ΑΒΓ' ü2 || fail "no row"

begin 17 "No terminal and no password"
unset PGSCRAPE_SOURCE_PASSWORD PGSCRAPE_BASELINE_PASSWORD PGSCRAPE_TARGET_PASSWORD
HOME=$work run 2 export job.yaml --username alice --force
shows "No password"

begin 18 "The password is in no file"
rm -f processes
if grep -rlF -- "$password" .; then fail "found"; fi

echo "All steps passed: $form, pgscrape $version, PostgreSQL $postgres, $(uname -sm)"
