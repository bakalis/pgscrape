# pgscrape manual

For building and a first run, see [README.md](README.md).

- [How it works](#how-it-works)
- [Daily work](#daily-work)
- [Commands](#commands)
- [The input file](#the-input-file)
- [Usernames and passwords](#usernames-and-passwords)
- [Variables in a .env file](#variables-in-a-env-file)
- [Roles with other names](#roles-with-other-names)
- [In a container](#in-a-container)
- [Related objects](#related-objects)
- [Rows](#rows)
- [Locks and destructive changes](#locks-and-destructive-changes)
- [Files that pgscrape writes](#files-that-pgscrape-writes)
- [Troubleshooting](#troubleshooting)

## How it works

- The **source** is the database whose state you want. pgscrape only reads it.
- The **baseline** is the initial state to be changed: a live database, or the output folder of an
  earlier run.
- The **target** is the database that `apply` changes and `verify` checks.

`export` writes everything a new database needs. `diff` writes only what differs. Both read the source
from one snapshot, so the tables agree with each other even while the source is in use.

## Daily work

**See what belongs to a table**

    pgscrape inspect job.yaml --username alice

The last column is the setting that copies each object. `--json` prints the same for programs.

**Copy to a new database**

    pgscrape export job.yaml --username alice
    psql -X -v ON_ERROR_STOP=1 -d "$TARGET" -f out/v1/run.sql

**Bring an existing database into line**

Set `baseline` to its address, `target` to the same address, and `output.folder` to a new folder. Then:

    pgscrape diff job.yaml --username alice      # read report.md in the output folder
    pgscrape apply job.yaml --username alice
    pgscrape verify job.yaml --username alice

If someone edits one of the affected rows after the diff was made, the script stops and changes
nothing.

**Compare without the old database**

Set `baseline` to an earlier output folder, such as `./out/v1`. `select`, `data` and `include` must be
the same as in that run.

**Change the structure too**

Most changes to existing tables need a lock, so the first diff often returns code 3. Its report names
each change and what it needs. Decide, then allow it for this run:

    pgscrape diff job.yaml --username alice --force --set diff.locks=brief

**Allow deletes for one run**

    pgscrape diff job.yaml --username alice --set diff.allow_destructive=delete

## Commands

Every command takes the input file as its argument; without one it uses `pgscrape.yaml` in the current
folder. Only `apply` writes to your databases. A diff between two PostgreSQL major versions also
creates temporary databases on the `scratch` server.

| Switch | Does |
| --- | --- |
| `--username` | Sets who connects; see Usernames and passwords for the per-database switches |
| `--ask-password` | Always asks, even if a password is stored |
| `--dry-run` | Prints the plan and writes nothing |
| `--force` | Replaces the output folder of an earlier run; never another folder |
| `--allow-large-tables` | Reads tables above `data.max_rows` without asking |
| `--yes` | Skips the confirmation in `apply` |
| `--json` | Prints `inspect` results as JSON |
| `--set name=value` | Overrides one setting for this run, for example `--set diff.locks=brief` |

**Exit codes**

| Code | Meaning |
| --- | --- |
| 0 | Success; for `diff`, also when nothing differs |
| 1 | Error |
| 2 | Invalid options or configuration |
| 3 | `diff` needs a destructive change or a lock level that was not allowed |
| 4 | `diff` or `verify` found differences it cannot generate SQL for |
| 5 | A data table is above `max_rows` |

## The input file

Unknown settings, wrong types and conflicting options are errors, reported with their line before any
connection is made. Paths are relative to the file. `${NAME}` reads an environment variable, in any value and in
the names under `role_mappings`. Quote patterns that start with `*`.

### All options

```yaml
version: 1

# Database addresses, each alone or with who connects
source: postgresql://source-db:5432/app
baseline: postgresql://target-db:5432/app   # diff only: an address or an earlier output folder
target:                                     # apply and verify only
  address: postgresql://target-db:5432/app
  username: ${TARGET_USER}
  password: ${TARGET_PASSWORD}
scratch: postgresql://scratch-db:5432/postgres   # only when source and baseline versions differ

output:
  folder: ./out/v2
  format: insert              # insert | copy
  single_file: false          # true: one file that any SQL client can run

select:
  schemas: [app]              # names or * patterns
  exclude_schemas: ['*_old']  # an exclusion always wins
  tables: ['billing.plan_*']  # added to the schemas above
  exclude_tables: [app.audit_log]
  structure: true             # false: rows only

data:
  tables: ['app.*', 'billing.plan_*']   # empty: structure only
  exclude_tables: ['app.log_*']         # of those, tables that are created without rows
  max_rows: 100000            # per table
  no_key: error               # error | skip | replace
  large_objects: false        # needs large_object_columns under tables

include:                      # everything here is off by default
  foreign_keys: true
  indexes: true
  views: true
  materialized_views: false
  triggers: true
  functions: false
  policies: false
  comments: false
  privileges: false
  owner: false
  rules: false
  extended_statistics: false
  security_labels: false
  types: false                # types, sequences and so on: needed ones are always added
  sequences: false
  operators: false
  collations: false
  text_search: false
  extensions: false
  languages: false
  foreign_data: false
  user_mappings: false
  publications: false
  subscriptions: false
  event_triggers: false
  default_privileges: false
  roles: false
  database_settings: false
  tablespaces: false
  secrets: redact             # redact | keep
  outside_foreign_keys: omit  # omit | include | error
  expand_views: false         # true: add tables that a related view also needs

diff:
  locks: none                 # none | brief | any
  lock_timeout: 2s
  target_triggers: fire       # fire | disable
  allow_destructive: []       # drop, delete, cascade, rewrite, or all

tables:                       # settings for single tables
  app.config_rules:
    where: "tenant_id IS NULL"
    ignore_columns: [updated_at]    # diff only
    redact_columns: [api_secret]    # hidden in the report
  app.config_flags:
    key: [environment, name]        # used when there is no primary key

renames:
  - { table: app.config_rules, column: descr, to: description }

role_mappings:                # role on the source: its name on the target
  app_test: app_prod
```

## Usernames and passwords

The username goes in the command or in the input file. pgscrape then asks for the password, without showing what
you type.

| Switch | Sets the username for |
| --- | --- |
| `--username`, `-U` | Every connection |
| `--source-username` | The source only |
| `--baseline-username` | The baseline only |
| `--target-username` | The target only |
| `--scratch-username` | The scratch server only |

Or write both in the input file, where `source`, `baseline`, `target` and `scratch` can each have them:

```yaml
source:
  address: postgresql://source-db:5432/app
  username: ${SOURCE_USER}        # or the name itself
  password: ${SOURCE_PASSWORD}
```

- **A switch wins** over the username in the file. If it names somebody else, the password in the file is not used.
- **A variable that is not set,** or is empty, counts as not given: pgscrape looks further and then asks. So you only
  need those of the databases that a command uses.
- **A password can also be written as it is,** in quotes: `password: '...'`. Then everybody who can read the file has
  it: do not commit it, and run `chmod 600 job.yaml`.
- **Inside `{ }`, quote variables:** `{ address: '...', username: '${SOURCE_USER}' }`.
- **`--set source.username=alice`** works; `--set source.password` is an error, because others can see commands.
- Neither is ever written to the output folder.

pgscrape looks for a password in these places, in this order:

1. `PGSCRAPE_SOURCE_PASSWORD`, `PGSCRAPE_BASELINE_PASSWORD`, `PGSCRAPE_TARGET_PASSWORD` or
   `PGSCRAPE_SCRATCH_PASSWORD`
2. `password` in the input file
3. The PostgreSQL password file: `~/.pgpass`, on Windows `%APPDATA%\postgresql\pgpass.conf`, or the one
   that `PGPASSFILE` names

If none has it, pgscrape asks, or stops if nobody is at a terminal. `--ask-password` always asks. There is no password
switch, and a password inside a database address is an error.

## Variables in a .env file

pgscrape also reads variables from a file called `.env` in the folder of the input file:

```bash
SOURCE_USER=reader
SOURCE_PASSWORD='any $pecial # characters'
PGSCRAPE_PG_BIN=/opt/homebrew/opt/libpq/bin
```

- **For everything that pgscrape reads from the environment:** `${NAME}` in the input file, `PGSCRAPE_..._PASSWORD` and
  `PGSCRAPE_PG_BIN`. Other programs, such as `pg_dump`, do not see it.
- **A variable that is really set wins.**
- **One `NAME=value` a line,** and `#` starts a comment. Put a value with spaces or quotes in `'...'`. `$` has no meaning,
  so a value cannot use another variable. `export` in front is allowed, so that `source .env` works too.
- Do not commit it, and run `chmod 600 .env`.

## Roles with other names

If a role of the source has another name on the target, say so under `role_mappings`:

```yaml
role_mappings:
  app_test: app_prod              # source: target
  ${SOURCE_ROLE}: ${TARGET_ROLE}
```

The new names are used for owners, grants, default privileges, policies, user mappings and `include.roles`, in `export`,
`diff` and `verify`. Each needs its setting under `include`, such as `privileges: true`.

- Roles that are not listed keep their names. With `privileges: true`, grants that only the target has are still
  removed.
- A role that does not exist on the source is an error. So is giving two roles that are both used the same name.
- **Names inside code stay as they are:** in function bodies, in policy conditions such as `current_user = 'app_test'`,
  and in rows.
- `inspect`, and the comments in the SQL files, show the names of the source.

## In a container

    docker run --rm -it --user "$(id -u):$(id -g)" -v "$PWD:/work" pgscrape:0.1.0 diff

- **Files:** the container sees only the folder that you mount at `/work`. Keep the input file and the
  output folder in it. `--user` makes the files yours on Linux.
- **Typed passwords** need `-it`. Leave out `-t` in CI.
- **Stored passwords:** pass a variable on by its name, `--env PGSCRAPE_SOURCE_PASSWORD`, so that its
  value is not in the command. Or mount a password file:
  `-v "$HOME/.pgpass:/home/pgscrape/.pgpass:ro"`. Its owner must be the user of the container.
- **Variables** that the input file reads as `${NAME}` also need `--env NAME`, or a `.env` file next to it. Leave
  `PGSCRAPE_PG_BIN` out of that file, because the image has its own programs.
- **On Windows,** write `"${PWD}:/work"` in PowerShell and leave out `--user`.
- **A database on your own machine** is not `localhost` in the container. Docker Desktop calls it
  `host.docker.internal`. On Linux, add `--network host` instead and keep `localhost`.

## Related objects

Tables always come with their columns, defaults, owned sequences and constraints. Foreign keys, and
every other kind of object, are copied only if their setting under `include` is on. Whatever a copied
object needs, such as a type or a function in a column default, is added automatically.

`include: all` turns on most kinds; to change single ones as well, write
`include: { all: true, owner: true, views: false }`. It leaves out the kinds that depend on roles, hold secrets or act on the whole database.
The full list is under *Object coverage* in [docs/DESIGN.md](docs/DESIGN.md#object-coverage).

- Without `policies`, the copied table has no row-level security. The report warns about this.
- An object that needs a table you did not select is left out. For views, `expand_views` adds the table.
- Views in other schemas that read a selected table are copied too. `exclude_schemas` prevents that.
- Passwords in user mappings and subscriptions become `CHANGE_ME`, unless `include.secrets` is `keep`.
- In a diff, kinds that are off are neither compared nor dropped.

## Leaving things out

Every list of schemas or tables has a counterpart that takes names out again:

| Selects | Takes out of it | Effect |
| --- | --- | --- |
| `select.schemas` | `select.exclude_schemas` | Nothing of these schemas is copied |
| `select.tables` | `select.exclude_tables` | These tables are not copied at all |
| `data.tables` | `data.exclude_tables` | These tables are created, without their rows |

Both take names and `*` patterns, and work together: first everything that is selected, then without
everything that is excluded. **An exclusion always wins,** also over a table that is named under `tables` or that
a foreign key or view would add.

All tables of a schema, but three groups of them without rows:

```yaml
select:
  schemas: [app]
data:
  tables: ['app.*']
  exclude_tables: [app.sessions, 'app.log_*', 'app.audit_*']
```

- Excluding a partitioned table excludes its partitions. One partition can be excluded by its own name.
- What a copied object cannot exist without still comes along, such as the table it inherits from, but without rows. The
  report names it.
- An excluded table that does not exist is an error. For a schema it is a warning.

## Rows

Only the tables under `data.tables` bring their rows; the others are created empty. A partitioned table
brings the rows of all its partitions, except those under `data.exclude_tables`.

- **Limit:** for a table with more rows than `data.max_rows`, pgscrape shows its size and asks whether to read
  it anyway. If you say no, or nobody is at the terminal, the run stops with code 5 and writes nothing.
  `--allow-large-tables` says yes for `export`, `diff` and `verify`. `export --dry-run` lists such tables.
- **Very large tables:** once allowed, the rows of a table above the limit go through files instead of the memory, so
  its size does not matter. That takes about 5 times the size of the table on the disk with the output folder while it
  runs, and in a `diff` or `verify` as much again for the other side. `output.format: copy` loads faster. For a
  table above the limit without a key, the database has to sort the rows, for which it can use temporary files.
- **What still needs memory:** in a `diff` or `verify`, every row that differs. If millions do, export the table again
  instead, or give Java more: `java -Xmx16g -jar ...`, or `--env JAVA_TOOL_OPTIONS=-Xmx16g` for the container.
- **Do not raise `max_rows` for them:** below the limit, rows are always held in memory. Use `--allow-large-tables`.
- **Filter:** `where` under `tables` is an SQL condition. If a copied row would refer to a row that is
  left out, the run stops and says how many there are. This needs `include.foreign_keys`.
- **Key:** the primary key, or a unique index on columns that are never null. Set `key` under `tables` to
  use other columns.
- **Sequences** continue where they are on the source.
- **Rows only:** `select.structure: false` fills tables that already exist on the target and are empty.
- **Large objects** need `data.large_objects: true`, and the columns that refer to them under
  `large_object_columns`.
- **No key:** `diff` stops at a table without one. Set `data.no_key` to `skip` to leave its rows alone,
  or to `replace` to delete and load them all when any differ.
- **IDs are copied as they are.** A row must have the same ID in every environment. With another `key`,
  the diff stops if the IDs differ and a foreign key refers to them.
- **Columns that differ on purpose**, such as `updated_at`, go under `ignore_columns`. Those under
  `redact_columns` are hidden in the report, but not in the SQL files or `state/`.
- **`output.format: copy`** loads faster, but only `psql` can run the files.

## Locks and destructive changes

| `diff.locks` | Allows | Effect on other sessions |
| --- | --- | --- |
| `none` (default) | Row changes, new objects, concurrent index builds | Only writes to the changed rows wait |
| `brief` | Quick changes to existing tables, such as adding a column | Reads and writes wait for a moment |
| `any` | Changes that scan or rewrite a table | Reads and writes can wait for the whole run |

| `diff.allow_destructive` | Allows |
| --- | --- |
| `drop` | Removing tables, columns, types, views, functions or sequences |
| `delete` | Deleting rows |
| `cascade` | Deletes that also change rows in tables outside the selection |
| `rewrite` | Column type changes, which can lose precision |

If a diff needs something that is not allowed, it writes only `report.md` and returns code 3.

### Changes to tables

| Change | `locks` | `allow_destructive` |
| --- | --- | --- |
| New table, index, sequence, type or enum value | `none` | |
| New table with a foreign key to an existing one | `brief` | |
| New column that may be null, or has a constant default | `brief` | |
| New column that is `NOT NULL` without a default | `any` | |
| New or changed foreign key | `brief`; `any` on a partitioned table | |
| Changed default, or a removed constraint | `brief` | |
| New or changed primary key, unique, check or `NOT NULL` | `any` | |
| New index on a partitioned table | `any` | |
| Removed table, column or sequence | `brief` | `drop` |
| Longer `varchar`, or `varchar` to `text` | `brief` | |
| `integer` to `bigint` and similar | `any` | |
| Any other column type | `any` | `rewrite` |

- **Renames:** without an entry under `renames`, a renamed column is a drop and an add, and its values are
  lost. `table` is the old name when a table is renamed, and either name for a column. Everywhere else in
  the file, use the new names.
- **New columns** of a table whose rows are copied get the values of the source. If `where` leaves rows
  out, the diff stops at a column that those rows would have no value for.
- **Two PostgreSQL versions:** set `scratch` to a server where your role may create databases. It must not
  be the server of the source. The baseline must be a database, not a folder.
- **Indexes are built last**, after everything else is committed. If one fails, the other changes stay. Fix
  the cause and run `diff` again with the target as the baseline.
- **Never possible:** another partition key, and enum values that were removed or reordered.

### Changes to other objects

| Change | `locks` | `allow_destructive` |
| --- | --- | --- |
| New view, function, type, server, publication or statistics | `none` | |
| Changed function, type, domain default, statistics or publication | `none` | |
| New trigger, policy or rule on an existing table | `brief` | |
| Changed view, trigger, policy, rule or foreign table | `brief` | |
| Changed materialized view | `any` | |
| New or changed check, or `NOT NULL`, of a domain | `any` | |
| New partition | `none`; `brief` with foreign keys, `any` with a default partition | |
| Partition with another bound | `brief` or `any` | `drop` if its rows are copied |
| Comments, grants, default privileges, database settings | `none` | |
| Owner of a table, view or sequence | `brief` | |
| Tablespace | `any` | |
| Removed view, materialized view, trigger, policy, rule or partition | `brief` | `drop` |
| Removed function, type, server, publication or other object | `none` | `drop` |

- **Objects that rely on a change** are made anew with it, such as a view that reads a column whose type
  changes. If one is not selected, the diff stops and names it.
- **Related views count everywhere:** with `views: true`, a view in another schema that reads a selected
  table is compared too, and dropped if only the baseline has it and `drop` is allowed. `exclude_schemas`
  leaves it out.
- **Settings that are off** are not compared. An object that is made anew gets its owner, grants and
  comments back as they were.
- **Never dropped:** schemas, extensions, languages, transforms and access methods. The report names those
  that only the baseline has.
- **Passwords of servers and user mappings** are not compared. Those on the target stay.
- **Extensions** with different versions stop the diff while `extensions` is on. Update them by hand.
- **Materialized views** that exist already are not refreshed when the rows of their tables change.

## Files that pgscrape writes

| Path in the output folder | What it is |
| --- | --- |
| `run.sql` | Runs the numbered files in order |
| `00_preflight.sql` to `90_verify.sql`; `02_roles.sql` | The SQL; files with nothing to do are not written |
| `report.md` | What was included, added, changed and left out |
| `manifest.json` | Tool version, settings and file checksums |
| `state/` | The baseline for a later diff |

The files are the same on every operating system and in every language, so a folder written on one can be
the baseline on another. Only your user can open the folder.

The SQL files, `state/` and `report.md` contain real values. `redact_columns` hides columns in the
report only.

## Troubleshooting

| Message | What to do |
| --- | --- |
| Cannot run 'pg_dump' | Install the PostgreSQL client tools, and put them on the `PATH` or set `PGSCRAPE_PG_BIN` to their folder |
| pg_dump is version ..., older than the source | Set `PGSCRAPE_PG_BIN` to the folder of a newer version |
| No password for the source | There is no terminal to ask at: set `PGSCRAPE_SOURCE_PASSWORD`, `password` in the input file, or use `.pgpass`, which only you may be able to read |
| role_mappings: not a role on the source | Check the spelling. The name on the source comes first |
| pg_dump failed: ... permission denied | Your role needs `USAGE` on the schemas and `SELECT` on the tables and sequences. Kinds outside schemas, such as publications, make `pg_dump` read the whole database |
| pg_dump did not write: subscription ... | Subscriptions need a role that may read them, usually a superuser |
| More than data.max_rows rows | Leave the table out, filter it with `where`, raise the limit, or give `--allow-large-tables` |
| ... rows of A refer to rows of B that are not copied | Add B to `data.tables` or take it out of `data.exclude_tables`, or change the filters |
| The key ... does not identify every row | Choose other columns for `key` |
| Nothing identifies the rows of ... | Set `key` for the table, or `data.no_key` |
| Not possible: ... | Make these objects equal by hand, or leave them out. For rows only, set `select.structure: false` |
| ... It needs diff.locks: ... | Read *Changes to tables*, then allow it for this run |
| These objects are not defined as expected | Someone changed a view, function or other object after the diff: make a new diff |
| It has to be dropped for that, but it is used by ... | Something that is not selected is in the way: select it too, or change it by hand |
| updated partition constraint for default partition ... would be violated | Move the rows of the new partition out of the default partition first |
| These tables do not have the expected columns | The target changed after the diff, or is not the baseline: make a new diff |
| Everything but the indexes was changed | Read the error above it, fix the cause, and run `diff` again with the target as the baseline |
| The scratch server could not ... | It needs the extensions of the source, and a role that may create databases |
| Another version of pgscrape wrote the baseline | Make a new export, or use a database as the baseline |
| Rows of ... swap values of ... | Two rows exchange a unique value: allow `diff.locks: any` for this run |
| Expected ... updates of ..., got ... | Someone edited the target after the diff: make a new diff |
| Rows of ... do not have the values of the source | A trigger changed them: use `ignore_columns`, or `target_triggers: disable` with `locks: brief` |
| ... was made with other settings | `select`, `data.tables`, `data.exclude_tables`, `include` and `where` must be those of the baseline folder |
| canceling statement due to lock timeout | Another session holds one of the rows: try again, or raise `diff.lock_timeout` |
| The target already has: ... | An export needs a target without these objects |
| The target lacks roles that do not exist | Create them, or turn on `include.roles` |
| invalid command \restrict | Your `psql` is too old: use one from the same folder as `pg_dump` |
