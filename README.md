# pgscrape

Copy configuration data, and the structure around it, between PostgreSQL databases.

You list schemas and tables in one YAML file. pgscrape writes SQL files that recreate them on a new
database, or that bring an existing database into line. You can review and commit the files before
anything runs.

```yaml
# pgscrape.yaml
version: 1
source: postgresql://source-db:5432/app
output:
  folder: ./out/v1
select:
  schemas: [app]
data:
  tables: ["app.config_*"]
include:
  views: true
  triggers: true
  indexes: true
```

## What it does

- Copies the structure of whole schemas or single tables, with everything they need to exist.
- Shows related views, triggers, indexes and other objects, and copies only the kinds you turn on.
- Names everything it found but did not copy.
- Only reads the source, from one snapshot, and never saves your password.
- Copies rows from the tables you name, and refuses large tables.
- Compares a source with a live database or an earlier output folder, and writes only what changed.
  Unless you allow more, it never blocks other sessions and never deletes anything.

It is made for small tables that hold settings, not for bulk data.

## Install

pgscrape works with PostgreSQL 15 to 19. It is not published anywhere yet, so build it first. That needs
JDK 25 or newer and Maven:

    mvn verify

Then use it in one of two ways. The rest of this page writes `pgscrape` for either.

**As a JAR.** Needs Java 25 or newer, and `pg_dump`, `pg_restore` and `psql`, at least as new as the
source server. If they are not on the `PATH`, set `PGSCRAPE_PG_BIN` to their folder.

    alias pgscrape="java -jar $PWD/target/pgscrape-0.1.0-all.jar"

On Windows, in PowerShell:

    $jar = "$PWD\target\pgscrape-0.1.0-all.jar"
    function pgscrape { java -jar $jar @args }

**As a container.** Needs only Docker; Java and the PostgreSQL 19 tools are in the image.

    packaging/build-image.sh
    alias pgscrape='docker run --rm -it --user "$(id -u):$(id -g)" -v "$PWD:/work" pgscrape:0.1.0'

On Windows, in PowerShell:

    docker build -f packaging/Dockerfile --build-arg VERSION=0.1.0 -t pgscrape:0.1.0 .
    function pgscrape { docker run --rm -it -v "${PWD}:/work" pgscrape:0.1.0 @args }

The container sees only the current folder. See _In a container_ in [MANUAL.md](MANUAL.md#in-a-container)
for passwords, and for databases on your own machine.

## First steps

1. Write an input file, then edit it:

       pgscrape init

2. See what belongs to the selected tables:

       pgscrape inspect --username alice

3. Write the SQL files, and read `out/v1/report.md`:

       pgscrape export --username alice

4. Load them into a new database:

       psql -X -v ON_ERROR_STOP=1 -d "$TARGET" -f out/v1/run.sql

**The output contains real values**, including any API keys in your configuration tables. Check it
before you commit it.

## Commands

| Command   | What it does                                            |
| --------- | ------------------------------------------------------- |
| `init`    | Writes a starter input file with every option explained |
| `inspect` | Shows what is related to the selected tables            |
| `export`  | Writes SQL files for a new database                     |
| `diff`    | Writes SQL files that align the baseline                |
| `apply`   | Runs the output folder against the target, after asking |
| `verify`  | Checks that the target matches the source               |

## Status

Version 0.1.0. All milestones of the plan are built. It is tested on PostgreSQL 15 to 19 with test
databases, on an Apple Silicon Mac and in Linux containers. It is written for Windows as well, but so far
only tested with a simulated one. It has not been used on a real database yet. Start with `pgscrape diff --dry-run`, which writes nothing.

## More

- [MANUAL.md](MANUAL.md): every setting and command
- [docs/DESIGN.md](docs/DESIGN.md): how it works inside, and the plan
- [docs/SMOKE-TEST.md](docs/SMOKE-TEST.md): how to make a release, and what to try before one
