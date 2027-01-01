# pgscrape — Design Spec

2026-12-29 · @Dimitris

## How to use this doc

This is the build spec for **pgscrape**, a Java 25 command-line tool. It reads one YAML file, and writes SQL files that copy configuration tables and the structure around them between PostgreSQL databases, or that bring an existing database into line.

It was imported on 29 December 2026 from the Claude Doc [PostgreSQL copy and diff tool: specification](https://claude.ai/artifact/2KqHgHSd3cxj3KkGvyRowJ) and arranged like the wfstack spec. From now on, this file is the one to change.

**For the coding agent (Claude Code):**

- Build in the order given in *Milestones*. Do not start a milestone before the previous one meets its "Done when".
- Sections marked **MISSING** name facts nobody has supplied yet. Never invent a value for them. Implement the default in *Missing information*, make it configurable where that makes sense, and add a `TODO(MISSING-<id>)` comment.
- Pin each dependency to the latest stable release on Maven Central when a milestone first needs it, and record it in `pom.xml`.
- Keep the generated SQL readable. Users review it before they run it.
- When the code settles or departs from this text, add it to the *Implementation log*, and to *Differences from this spec* if a section below is no longer right.

## Status

On 30 December 2026, all milestones are built, as version 0.1.0. `diff` writes SQL for rows and for every kind of object. Where PostgreSQL has no safe way to make a change, it names the change and stops.

| # | Built | Still to confirm |
| --- | --- | --- |
| 0 | Project skeleton, formatting, documents | The assumed answers in *Missing information* |
| 1 | Input file, `init`, `inspect`, selection, every `include` setting, archive filter, secret redaction, `run.sql` | A run on a real database; security labels and tablespaces, which the tests do not cover; Windows and Linux |
| 2 | Row limit, `INSERT` and `COPY` output, filters, sequences, large objects, rows without structure, state folder | A run on real configuration tables |
| 3 | Row comparison with a database or a folder, scripts that do not block, drift checks, report, `apply`, `verify` | A run on two real environments |
| 4 | Schema diff for tables, with lock levels and destructive classes, `renames`, and `scratch` for two versions | A run on your real schemas, which is what the trial of `pg-delta` was meant to show |
| 5 | Schema diff for views, functions, triggers, policies, partitions, domains, grants, comments, owners, settings and all other kinds | The same; security labels, which no test covers |
| 6 | JAR and container image for ARM and Intel, a scripted smoke test, install and release instructions | Where to publish; a run on a real Windows machine |

- **Tests:** 87 unit tests, and 92 integration tests on each of PostgreSQL 15 to 19. In one of them, a database with an object of almost every kind is exported and loaded, and `pg_dump` then writes the same structure for both. Another exports while three sessions write, and checks that the copy has no half-finished change. A third makes 40 random pairs of rows in tables that refer to each other, and brings each pair into line. For milestones 4 and 5, pairs of databases have every kind of difference at once, in both directions; after `apply`, `pg_dump` writes the same structure for both. `RandomDiffIT` does the same with 15 random pairs of schemas with rows. More of them run with `-Dpg.seeds=1-200`.
- **Next:** a run on real databases, and a decision on where to publish (MISSING-07).
- **Biggest open risk:** the schema diff, which has many edge cases and has only seen test schemas. Run `pgscrape diff --dry-run` on your real ones.

## Differences from this spec

Where the code and the sections below disagree, the code and this table are right.

| Area | Built as | Why |
| --- | --- | --- |
| Comments, grants and security labels | Matched through the dependencies that `pg_restore --list --verbose` prints, not by name | Exact, and needs no parsing of names |
| `CREATE SCHEMA` | Written by pgscrape, with `IF NOT EXISTS` | A single table can go into a schema that the target already has |
| `include: all` with other settings | Also `include: { all: true, owner: true }` | YAML cannot combine `all` with settings turned on by name |
| Export folder | Event triggers and database settings are in `60_database.sql` | Event triggers must come after the refresh in file 50 |
| Tables without a key | Sorted by the text of their values | The files stay the same for the same rows (R7) |
| Row values | `column::text` for built-in types, `format('%s', column)` for others | A type of the user's can have its own cast to text, which loses the real value |
| `tables.<name>.key` | Used even if there is a primary key | A natural key is the way to pair rows whose IDs differ |
| A diff that is not allowed | Writes `manifest.json` beside `report.md` | Without it, `--force` would not replace the folder |
| `verify` | Returns code 4 for any difference | A script that calls it needs to see that something differs |
| Order of row changes | Worked out for single rows, not tables | Tables that refer to each other seldom have rows that do |
| Old values in scripts | Compared as text | Some types, such as `json`, have no `=` |
| Schema diff engine | Our own; `pg-delta` was not tried | Your decision of 29 December 2026 |
| Policies | Replaced, not altered | `ALTER POLICY` cannot change everything, and replacing takes the same lock |
| Servers and user mappings | Altered, option by option | Passwords are never compared or written, so those on the target stay |
| Extensions, languages, transforms, access methods and schemas that only the baseline has | Never dropped; the report names them | Too much can depend on them |
| `USING` expression for a type change | Always the plain cast; the input file has no setting for another one | The schema of the input file never had one |
| Two PostgreSQL versions with a folder as baseline | An error; the baseline must be a database | A state folder has no SQL that could be loaded on `scratch` |
| Diff folder | Also `50_refresh.sql` for new materialized views and `55_database.sql` for event triggers and database settings | Both must come after the rows |
| `run.sql` | File 60 runs last, after `90_verify.sql` and `COMMIT` | The checks belong to the transaction |
| `lock_timeout` in file 60 | Off for `CREATE INDEX CONCURRENTLY` and `DROP INDEX CONCURRENTLY` | They wait for others without making anyone wait |
| Order of the data files | Parents before children, then by name | Rows can also be loaded into tables that already have foreign keys |
| `\restrict` lines | pgscrape puts one pair with its own random key around each file | One file is made of several `pg_restore` outputs |
| Superuser check in preflight | A warning, not an error | Managed services let other roles create some of these objects |
| `--force` | Replaces only a folder with a `manifest.json` | A wrong `output.folder` must not delete other files |

## Overview

`pgscrape` is a command-line tool that copies configuration data, and the structure around it, between PostgreSQL databases. It writes SQL files that recreate selected schemas or tables on a new database. In diff mode, it compares a source with an initial state and writes the SQL that brings the initial state into line.

It is built for small tables that hold settings, not for bulk data. Views, triggers, indexes and similar objects are copied only when asked for. By default it never takes a lock that blocks other sessions from reading a table or writing to other rows.

Two terms are used throughout:

- **Source**: the database whose state you want.
- **Baseline**: the initial state to be changed. It is either a live database or the output folder of an earlier run.

### Scope

Version 1 covers one-way copies and diffs between PostgreSQL databases, for the objects listed below.

### Requirements

| ID | Requirement |
| --- | --- |
| R1 | Select one or more schemas, by name or pattern |
| R2 | Select one or more tables, by name or pattern, alone or alongside schemas |
| R3 | Choose structure only, or structure and data, globally and per table |
| R4 | Write SQL files that recreate the selected state on a new database |
| R5 | Diff a source against a baseline and write SQL files that align the baseline |
| R6 | Read the source from one consistent snapshot, with no writes to it |
| R7 | Produce identical files for identical input, so output can be committed and reviewed |
| R8 | Report everything found but not copied; never skip silently |
| R9 | Look up the views, triggers, indexes and other objects related to a table |
| R10 | Copy each of those kinds only when its setting is on |
| R11 | By default, take no lock that blocks reads, or writes to other rows |
| R12 | Refuse to copy data from a table above a row limit |
| R13 | Read every option from one input file, and reject files with mistakes before connecting |
| R14 | Cover every kind of PostgreSQL object, or name it in the report |
| R15 | Take usernames in the command and passwords from a hidden prompt, or both from the input file, and never store either password or prompt input |

### Not in version 1

- Bulk data: tables above the row limit, 100,000 rows by default
- Role passwords, creating tablespaces, and server configuration files
- Rows in foreign tables
- Continuous replication or two-way sync
- Data masking
- Lock-free changes to the structure of existing tables; these need an explicit setting

### Versions

Source and target can be PostgreSQL 15 to 19, the [currently supported releases](https://www.postgresql.org/docs/17//app-pgdump.html). The target must be the same major version as the source, or newer. `pg_dump` must be at least as new as the source, because it [refuses to dump from a newer server](https://www.postgresql.org/docs/18/app-pgdump.html).

## Decisions

These are settled. Change them only with the user's agreement.

| Decision | Choice | Reason |
| --- | --- | --- |
| How it is configured | One YAML input file per job | A job can be reviewed, committed and repeated |
| What is copied | Tables by default; one opt-in setting for each other kind of object | You see and choose what comes along |
| Locking | Row writes only, unless a stronger level is allowed | Runs beside live traffic without a maintenance window |
| Structure export | Use `pg_dump`, then filter its archive by object ID | It already handles PostgreSQL’s full DDL |
| Data diff | Compare full rows in memory, matched by primary key | Simple and exact at this size, and the report can show old and new values |
| Schema diff | Own engine over a catalog model, limited to a stated list of objects | Existing tools don’t cover data, table-level selection and offline baselines together |
| Language | Java 25 | Long-term support release, with a mature PostgreSQL driver (pgJDBC) |

## Architecture

Export and diff differ only in the middle two stages. They share the reader, the writer and the state format.

```mermaid
flowchart TD
  source["<b>Source database</b><br/>The state you want<br/>Read-only, one shared snapshot"] --> reader
  baseline["<b>Baseline (diff only)</b><br/>A live database, or<br/>the state folder of an earlier run"] --> reader
  reader["<b>Catalog reader and selector</b><br/>Reads system catalogs into one typed model<br/>Finds related views, triggers and indexes; keeps the kinds you opted into"]
  reader -- export --> structure["<b>Structure exporter</b><br/>Runs pg_dump into an archive<br/>Keeps only the selected object IDs"]
  reader -- diff --> sdiff["<b>Schema differ</b><br/>Compares the two catalog models<br/>Labels each change by lock and data loss"]
  structure --> dexp["<b>Data exporter</b><br/>Checks the row limit, writes INSERT files<br/>Saves the rows as state"]
  sdiff --> ddiff["<b>Data differ</b><br/>Compares full rows, matched by key<br/>Emits inserts, updates and deletes"]
  dexp --> writer
  ddiff --> writer["<b>Script writer</b><br/>Orders files, sets transactions, adds preflight and verification checks"]
  writer --> output["<b>Output folder: SQL files, report, manifest, state</b><br/>The state part can be the baseline of the next diff"]
  output -.-> baseline
```

### Core interfaces

```java
/** Hides whether the initial state is live or on disk. */
public interface Baseline extends AutoCloseable {
    CatalogModel catalog();
    List<Row> rows(TableRef table);
}

/** Values are in PostgreSQL's text form; a null element means SQL NULL. */
public record Row(List<String> key, List<String> values) {}

public enum LockLevel { NONE, BRIEF, ANY }

public enum DestructiveClass { NONE, DROP, DELETE, CASCADE, REWRITE }

/** One difference, with what it costs to apply. */
public record Change(
        ObjectRef object,
        String sql,
        List<ObjectRef> dependsOn,
        LockLevel lock,
        DestructiveClass destructive) {}

/** Can be backed by our engine or an external one. */
public interface SchemaDiffer {
    List<Change> diff(CatalogModel from, CatalogModel to, DiffOptions options);
}
```

`List.of` rejects nulls, so `Row` values need a list type that allows them.

### Existing diff engines

The recommendation is a purpose-built engine behind `SchemaDiffer`, after a short trial of `pg-delta`. All three are schema tools, so the data diff has to be built either way.

| Tool | Versions | Why not the default |
| --- | --- | --- |
| [pg-delta](https://supabase.com/blog/declarative-schemas-2-0-pg-delta) | 14 to 18 | Broadest coverage of the three, but alpha, and distributed through npm |
| [pg-schema-diff](https://docsearch.algolia.com/mcp/docs/repo/stripe/pg-schema-diff) | 14 to 17 | Written in Go, and enums are the only custom types it supports |
| [pgschema](https://docsearch.algolia.com/mcp/docs/repo/pgplex/pgschema) | 14 to 18 | Manages a single schema |

## Input file and commands

Every option lives in one YAML file, except credentials. The command line says what to do, which file to use and who is connecting, so a job can be reviewed, committed and repeated.

```bash
pgscrape init    config-copy.yaml                    # write a starter file with every option explained
pgscrape inspect config-copy.yaml --username alice   # see what is related to the selected tables
pgscrape export  config-copy.yaml --username alice   # write SQL files for a new database
pgscrape diff    config-copy.yaml --username alice   # write SQL files that align the baseline
pgscrape apply   config-copy.yaml --username alice   # run the output folder against the target
pgscrape verify  config-copy.yaml --username alice   # check that the target matches
```

Without a file name, the tool looks for `pgscrape.yaml` in the current folder. Only `apply` writes to a database.

### Usernames and passwords

The input file holds each database’s address, and can hold the username and password. Otherwise the username goes in the command, and the tool then asks for the password without showing what is typed:

```text
$ pgscrape diff config-copy.yaml --username alice --baseline-username bob
Password for alice at source-db:5432/app (source):
Password for bob at target-db:5432/app (baseline):
```

| Switch | Sets the username for |
| --- | --- |
| `--username`, `-U` | Every connection |
| `--source-username` | The source only |
| `--baseline-username` | The baseline only |
| `--target-username` | The target only |
| `--scratch-username` | The scratch server only |

A specific switch overrides `--username`. If no username is given, the tool asks for that too.

- **Only what is needed.** The tool asks once for each server and username the command uses. A diff against an earlier output folder asks only for the source.
- **Before any work.** The input file is checked first, then passwords are requested and every connection is tested.
- **Nothing on screen.** No characters or asterisks appear, so the password’s length stays private. This is also how `psql` behaves.
- **No password switch,** and not with `--set` either. A password in the command would show up in shell history and in the system’s list of running programs.
- **Never saved.** pgscrape keeps passwords in memory for the run. They are not written to logs, the report, the manifest or the state folder.
- **One attempt.** A wrong password stops the run with code 1, to avoid locking the account.

#### Scheduled jobs and CI

There is nobody to answer a prompt there, so the tool looks in these places, in order, before asking:

1. `PGSCRAPE_SOURCE_PASSWORD`, `PGSCRAPE_BASELINE_PASSWORD`, `PGSCRAPE_TARGET_PASSWORD` or `PGSCRAPE_SCRATCH_PASSWORD`, set by the CI system’s secret store
2. `password` in the input file, unless the command names another user
3. The standard PostgreSQL password file, `.pgpass`
4. The prompt, if a person is at a terminal

If none of these gives a password, the run stops with code 2 instead of waiting. `--ask-password` skips the first three and always asks. In a container, the prompt needs an interactive session, such as `docker run -it`.

### A typical file

Most files need only a few lines, because every other option has a default. This one copies the structure of a schema, rows from its configuration tables, and three kinds of related object:

```yaml
version: 1
source: postgresql://source-db:5432/app
output:
  folder: ./out/v1
select:
  schemas: [app]
data:
  tables: ['app.config_*']
include:
  views: true
  triggers: true
  indexes: true
```

To diff instead, add a `baseline` and change the output folder:

```yaml
baseline: ./out/v1        # a folder from an earlier run, or a database address
output:
  folder: ./out/v2
```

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

### Rules for the file

- **Passwords have a place of their own.** A connection is an address, or `address` with `username` and `password`. A password in the address itself is an error, because addresses are shown. The command overrides a username. `${NAME}` reads an environment variable, for example when the address differs between environments; a missing one is an error, except in `username` and `password`, which only matter once the database is used.
- **Mistakes stop the run.** Unknown settings, wrong types and conflicting options return code 2 with the line number, before any connection is made.
- **Paths are relative to the file**, so a job works from any folder.
- **Editor help.** A published JSON Schema gives completion and checking in editors that support it.
- **Patterns need quotes** when they start with `*`, because YAML gives that character another meaning.
- **Runs are traceable.** `manifest.json` records the resolved settings, without connection details.

When the baseline is a folder, `select`, `data` and `include` must match the settings recorded there. If they don’t, the run stops and lists the differences.

### Run-time switches

A few switches remain on the command line because they describe one run, not the job.

| Switch | Does |
| --- | --- |
| `--username` | Sets who connects; see Usernames and passwords for the per-database switches |
| `--ask-password` | Always asks, even if a password is stored |
| `--allow-large-tables` | Reads tables above `max_rows` without asking |
| `--dry-run` | Prints the plan and writes nothing |
| `--force` | Replaces a non-empty output folder |
| `--yes` | Skips the confirmation in `apply` |
| `--json` | Prints `inspect` results as JSON |
| `--set name=value` | Overrides one setting for this run, for example `--set diff.locks=brief` |

Use `--set` rather than the file for `diff.allow_destructive`. Left in the file, that permission applies to every later run.

### Exit codes

| Code | Meaning |
| --- | --- |
| 0 | Success; for `diff`, also when nothing differs |
| 1 | Error |
| 2 | Invalid options or configuration |
| 3 | `diff` needs a destructive change or a lock level that was not allowed |
| 4 | `diff` or `verify` found differences it cannot generate SQL for |
| 5 | A data table is above `max_rows` |

## Object coverage

Tables, their constraints and their details are always copied. Everything else is opt-in.

Diff handles each kind in one of three ways:

- **Alter**: changes only what differs.
- **Replace**: drops and recreates the object when its definition differs.
- **Report**: lists the difference and generates no SQL.

### Tables and what is attached to them

| Object | Setting under `include` | Diff |
| --- | --- | --- |
| Tables: columns, defaults, identity and generated columns, owned sequences | Always | Alter |
| Primary keys, unique, check, not-null and exclusion constraints | Always | Alter |
| Table details: inheritance, storage options, compression, unlogged, replica identity, statistics targets | Always | Alter |
| Foreign keys | `foreign_keys` | Alter |
| Indexes | `indexes` | Replace |
| Views | `views` | Alter or replace |
| Materialized views | `materialized_views` | Replace |
| Triggers, with the functions they call | `triggers` | Replace |
| Rewrite rules | `rules` | Replace |
| Row-level security and policies | `policies` | Alter |
| Extended statistics | `extended_statistics` | Replace |
| Comments | `comments` | Alter |
| Security labels | `security_labels` | Alter |

### Other objects in a schema

These are added automatically when a copied object needs them. The setting copies all of them in the selected schemas, used or not.

| Object | Setting under `include` | Diff |
| --- | --- | --- |
| Functions, procedures, aggregates and window functions | `functions` | Alter or replace |
| Enums and domains | `types` | Alter |
| Composite, range and base types | `types` | Replace if unused by a table, otherwise report |
| Standalone sequences | `sequences` | Alter |
| Operators, operator classes and families, casts | `operators` | Replace |
| Collations and encoding conversions | `collations` | Replace if unused, otherwise report |
| Text search configurations, dictionaries, parsers and templates | `text_search` | Replace |
| Foreign tables, without rows | `foreign_data` | Replace |

### Objects that belong to the database or server

| Object | Setting under `include` | Diff |
| --- | --- | --- |
| Extensions, all installed | `extensions` | Create if missing; report version differences |
| Procedural languages, transforms and access methods | `languages` | Create if missing |
| Foreign data wrappers and servers | `foreign_data` | Replace |
| User mappings for foreign servers | `user_mappings` | Replace |
| Publications | `publications` | Alter |
| Subscriptions | `subscriptions` | Report |
| Event triggers | `event_triggers` | Replace |
| Grants | `privileges` | Alter |
| Default privileges | `default_privileges` | Alter |
| Ownership | `owner` | Alter |
| Roles used by copied objects | `roles` | Create if missing |
| Database settings, from `ALTER DATABASE ... SET` | `database_settings` | Alter |
| Tablespace placement | `tablespaces` | Alter; the tablespace must already exist |

Large objects count as data, so they have their own setting: `data.large_objects`. It copies those referenced by the columns you name for each table.

`include: all` turns on everything except the kinds that depend on roles, hold secrets or act on the whole database. Those are `owner`, `privileges`, `default_privileges`, `roles`, `user_mappings`, `publications`, `subscriptions`, `event_triggers`, `tablespaces` and `database_settings`. Turn each of these on by name.

### Special cases

- **Passwords.** `pg_dump` writes the passwords of user mappings and subscriptions in plain text. The tool replaces them with `CHANGE_ME` and lists them in the report, unless `include.secrets` is `keep`.
- **Subscriptions** are created without connecting, so no data flows until you enable them.
- **Publications** are copied when they contain a selected table, and list only the selected tables. One defined for all tables is copied as it is, with a warning.
- **Event triggers** affect every later structure change on the target, so they are created last.
- **Roles** are created without passwords, in `02_roles.sql`. They belong to the whole server, so existing roles are never changed or dropped.
- **Extension members** are not copied one by one. `CREATE EXTENSION` creates them.
- **Superuser rights** may be needed on the target for foreign data wrappers, event triggers, some languages and publications for all tables. Preflight checks this.

### Kinds the tool does not know

New PostgreSQL versions add objects and options. If the catalog or the `pg_dump` archive contains a kind not listed here, the report names it and the run returns code 4. Nothing is skipped silently.

PostgreSQL 19 needs its own cases in the tests, such as [publications that exclude tables or cover sequences, subscriptions that use a foreign server, and check constraints that are not enforced](https://www.postgresql.org/docs/19/release-19.html).

Partitioned tables are copied with their partitions. Diff can add, attach and detach partitions; changing the partition key is an error. So is removing or reordering enum values.

## Selection and dependencies

The selection is the matched schemas and tables, the related objects whose settings are on, and whatever those need to exist. `pg_dump -t` [does not add dependencies](https://www.postgresql.org/docs/18/app-pgdump.html), so its table dumps may fail on a clean database. This tool closes that gap.

1. Expand patterns against the source catalog. A pattern that matches nothing is an error.
2. Take the matched tables, with their columns, constraints and owned sequences. A partitioned table brings its partitions; a single partition brings its parent’s structure.
3. Look up related objects of every kind.
4. Keep the kinds that are on under `include`. List the others in the report, with counts and the setting for each.
5. Follow `pg_depend` to add the types, functions, sequences and extensions that kept objects need. These bring structure only, whatever the settings.

A function that something else requires, such as one in a column default, is copied even when `functions` is off. That setting is for the other functions in the selected schemas.

### Looking up related objects

`inspect` runs steps 1 to 3 and prints the result as a table or, with `--json`, as JSON. It reads only the system catalogs.

| Related object | Found through | Details shown |
| --- | --- | --- |
| Views and materialized views, direct or through other views | `pg_depend` and `pg_rewrite` | Tables and columns each view reads, and any it needs from outside the selection |
| Triggers | `pg_trigger` | Timing, events, function, enabled or not |
| Indexes | `pg_index` | Definition, unique or not, size |
| Foreign keys, in both directions | `pg_constraint` | Tables, columns, delete action |
| Policies | `pg_policy` | Command, roles, expression |
| Functions required by the above | `pg_depend` | Signature |
| Table size | `pg_class` | Estimated rows, and whether it is within `max_rows` |
| Rules, extended statistics, publications and every other kind | Each kind’s own catalog | Name, count and the setting that copies it |

Example output:

```text
app.config_rules        ~340 rows                            SETTING
  view     app.active_rules     reads id, name, enabled      views
  view     app.rule_owners      also needs app.users         views, expand_views
  trigger  trg_rules_audit      after update, app.audit()    triggers
  index    config_rules_name    btree (name)                 indexes
  fk in    app.rule_history     on delete cascade            foreign_keys
```

Two limits apply. PostgreSQL records which table columns a view reads, but not which one feeds each view column. And functions whose body is stored as text do not record the tables they use, so the report lists them as unchecked.

### Views that need other tables

A view may join a selected table to one you did not select. By default that view is left out, and the report names the missing tables. With `expand_views: true`, those tables are added with structure only, so a large table never brings its rows.

### What an excluded kind means in a diff

Kinds that are off are neither compared nor dropped. With `indexes` off, for example, extra indexes on the target stay as they are.

Leaving out policies has a security effect: the copied table has no row-level security. The report shows this as a warning whenever the source table has it.

### Foreign keys to unselected tables

This setting applies only when `foreign_keys` is on.

| `outside_foreign_keys` | Result |
| --- | --- |
| `omit` | The foreign key is left out and listed in the report |
| `include` | The referenced table is added, with data if the referencing table has data |
| `error` | The run stops and lists the tables to add |

`include` repeats until no outside foreign keys remain. The row limit still applies, so reaching a large table stops the run instead of copying it.

### Row filters

A `where` filter can leave child rows without their parents. The tool checks each selected foreign key within the snapshot and stops with a count if any filtered rows would be orphaned.

## Output files

Each run writes one self-contained folder. `run.sql` executes the files in order, so a new database needs one command:

```bash
psql -X -v ON_ERROR_STOP=1 -d "$TARGET" -f v1/run.sql
```

### Export folder

```text
v1/
  run.sql                     runs everything below in order
  00_preflight.sql            version, encoding, extensions, no name clashes
  10_pre_data.sql             schemas, types, functions, tables, views
  20_data/0001_app.users.sql  one file per table
  30_sequences.sql            current sequence values
  40_post_data.sql            indexes, constraints, foreign keys, triggers
  50_refresh.sql              materialized views, in dependency order
  90_verify.sql               row counts per table
  report.md                   what was included, added and omitted
  manifest.json               tool version, selection, file checksums
  state/                      baseline for a later diff
```

### Diff folder

```text
v2/
  run.sql
  00_preflight.sql            objects the diff expects are present
  05_enum_values.sql          committed separately, before the main transaction
  10_before_data.sql          drops, type changes; new types, functions, tables, columns
  20_data.sql                 inserts, updates, deletes
  30_sequences.sql            raised if behind, never lowered
  40_after_data.sql           constraints, foreign keys, triggers, views
  60_indexes.sql              built without blocking writes, after commit
  90_verify.sql
  report.md                   every change, with old and new values
  manifest.json  state/
```

Files with nothing to do are not written. A diff that finds only changed rows has no files 05, 10, 40 or 60.

With `include.roles` on, either folder also has `02_roles.sql`, which runs before the main transaction and creates only missing roles.

### Execution rules

- **Transactions.** `run.sql` runs everything in one transaction, except files 05 and 60. A failure undoes all of that transaction.
- **Why enum values are separate.** PostgreSQL rejects a new enum value used in the transaction that added it.
- **Why indexes are separate.** `CREATE INDEX CONCURRENTLY` cannot run inside a transaction. If it fails, it can leave an invalid index, which the file drops before retrying.
- **Not re-runnable.** An export expects a target without the selected objects, and preflight stops if any exist.
- **Single file.** `single_file: true` writes one SQL file with no `psql` commands. The `\restrict` lines that `pg_dump` adds are removed, so use it only with a source you trust.
- **Readable diffs.** Files carry no timestamps, objects have a fixed order, and rows are sorted by key. Run time is recorded only in `manifest.json`.

R7 needs a fixed `pg_dump --restrict-key`, but PostgreSQL [advises against that in general use](https://www.postgresql.org/docs/18/app-pgdump.html). The tool therefore lets `pg_dump` pick a random key, and excludes those lines when comparing or checksumming files.

### Same state, defined

Two databases match when the object kinds you opted into have equal catalog models and the selected rows are equal, apart from ignored columns. Sequences on the target must be at or beyond the source’s value. Physical layout, statistics, object IDs and column order are not compared.

## How export works

Structure and data are read from the same snapshot, so tables agree with each other even while the source is in use.

1. **Open the snapshot.** Start a `REPEATABLE READ READ ONLY` transaction and call `pg_export_snapshot()`.
2. **Resolve the selection.** Read the catalog, look up related objects and apply the settings.
3. **Check the row limit.** Before reading any data, count at most one row past the limit. If a table has more, ask, and stop unless the answer is yes or `--allow-large-tables` was given.
4. **Dump structure.** Run `pg_dump -Fc --schema-only --snapshot=<id>` for the schemas involved, with a short `--lock-wait-timeout`.
5. **Filter the archive.** `pg_restore -l` lists each entry with its type, catalog and object ID. Keep the entries in the selection and write them out with `pg_restore -L`.
6. **Read rows.** Select each data table by key order in the same snapshot, then write `INSERT` statements and the state copy.
7. **Check for structure changes.** Read the catalog again. If the selection changed during the run, start over.
8. **Write the rest.** Add sequence values, materialized view refreshes, checks, the report and the manifest.

The archive list from step 5 looks like this:

```text
847; 1247 16390 TYPE app mood postgres
220; 1259 16415 TABLE app emp postgres
3429; 0 0 COMMENT app TABLE emp postgres
3277; 2606 16422 FK CONSTRAINT app emp emp_dept_fkey postgres
```

The second and third numbers match the source’s `pg_class`, `pg_type` and similar IDs, so filtering needs no SQL parsing. Comments and grants have no ID, so they are matched by schema and object name.

A schema-limited dump leaves out objects that belong to the database: casts, foreign servers, publications, subscriptions and event triggers. When any of those settings is on, step 4 dumps the structure of the whole database and step 5 filters it. Roles, database settings and tablespaces are never in the archive, so the tool reads them from the catalogs.

The archive is a temporary file with mode `0600`, deleted after the run, because it can contain passwords.

### Data details

| Case | Handling |
| --- | --- |
| Generated columns | Left out; the target computes them |
| Identity columns | Values kept; `INSERT` uses `OVERRIDING SYSTEM VALUE` |
| Partitioned tables | Data copied per leaf partition; the row limit applies to the whole table |
| Row-level security | `row_security = off`, so a role that would see partial data gets an error |
| Tables without a key | Exported unsorted, with a note that file order may vary |
| Triggers and foreign keys | Created after the data, so loading neither fires nor checks them row by row |
| Sequences | Read separately; sequence values are not covered by the snapshot |
| `regclass` and other object-ID columns | Warned about; the values may not be valid on the target |

### Effect on the source

Reading takes only `ACCESS SHARE`, the lock any `SELECT` takes. It does not block reads or writes. It does make `ALTER TABLE`, `DROP` and `TRUNCATE` wait until the run ends, which should be quick for configuration tables.

The snapshot needs a session-level connection, so a transaction-mode pooler will not work.

## How diff works

Diff compares structure first, then rows, and writes both as one ordered set of changes.

### State folder

The `state/` folder lets a later diff run without the baseline database. Each diff writes a new one, so runs can be chained: `v1` to `v2` to `v3`.

| File | Contents |
| --- | --- |
| `catalog.json` | The catalog model of the selection, plus foreign keys that point into it from outside |
| `rows/<table>.jsonl` | The copied rows, one per line, in key order |
| `sequences.json` | Sequence values |
| `definitions.json` | The SQL definition of each object that diff replaces whole, with secrets redacted |

A state folder describes what the target *should* contain. If the target was edited since, use the live database as the baseline instead.

### Schema diff

1. Match objects by identity: schema and name, plus argument types for functions.
2. Compare normalized properties. Expressions and bodies come from PostgreSQL’s own functions, such as `pg_get_viewdef` and `pg_get_constraintdef`.
3. Turn each difference into a change: create, alter, replace or drop.
4. When a change blocks on dependents, such as a view over a column changing type, drop and recreate those dependents.
5. Order changes by dependency: creates run parents first, drops run children first.
6. Label each change with the lock level it needs and whether it is destructive.

| Difference | Generated SQL | `locks` |
| --- | --- | --- |
| New table, view or function | `CREATE` | `none`; `brief` if it has a foreign key to an existing table |
| New index | `CREATE INDEX CONCURRENTLY` in file 60 | `none`; `any` on a partitioned table |
| Enum value added | `ALTER TYPE ... ADD VALUE` in file 05 | `none` |
| New column, nullable or with a constant default | `ADD COLUMN` | `brief` |
| New `NOT NULL` column without a default | Add as nullable, fill in the data step, then `SET NOT NULL`; an error in structure-only mode | `any` |
| Function changed | `CREATE OR REPLACE`; drop and create if its return type changed | `none`, or `brief` if a trigger or view uses a dropped function |
| View changed | `CREATE OR REPLACE`, or drop and create | `brief` |
| New or changed trigger or policy | Create, or drop and create | `brief` |
| New foreign key | `ADD ... NOT VALID`, then `VALIDATE` | `brief` |
| Column or table removed | `DROP`, labelled destructive | `brief` |
| New unique or check constraint | `ADD CONSTRAINT` | `any` |
| Column type changed | `ALTER COLUMN ... TYPE ... USING`; an error if there is no cast and no expression in the configuration | `any` |

#### Objects that are replaced whole

Less common kinds, such as rules, operators and text search configurations, need no diff logic of their own. The tool compares the definition `pg_dump` writes for each side. If the text differs, it uses the drop and create statements from the archive.

- Both definitions must come from the same `pg_dump` major version. If a state folder used another version, the run stops and asks for a new export.
- Replacing an object is not labelled destructive, but removing one is.
- If other objects depend on it, they are recreated too when they are in the selection. Otherwise the change is reported.
- A new or changed rule needs `locks: brief`. Extended statistics and publications for named tables work with `locks: none`.

A rename becomes a drop and an add unless it is listed under `renames`.

Definition text can vary between major versions. If source and baseline versions differ, `scratch` is required: both structures are loaded into temporary databases on that server and compared there.

### Data diff

Both versions of a table are loaded into memory, matched by key and compared column by column. The row limit keeps this small.

| Comparison | Change |
| --- | --- |
| Key only in source | Insert |
| Key only in baseline | Delete, which must be allowed |
| Key in both, values differ | Update of the changed columns only |
| Key in both, values equal | None |

The report lists each change with old and new values:

```text
app.config_rules   1 insert, 1 update, 0 deletes
  + id=17   name=late_fee   enabled=true
  ~ id=4    enabled: true -> false
```

For comparison to be reliable:

- Values are compared in PostgreSQL’s text form, with the same `TimeZone`, `DateStyle`, `IntervalStyle`, `extra_float_digits` and `bytea_output` on every connection.
- Columns are listed by name, never `SELECT *`. Generated and ignored columns are left out.
- If the table’s columns changed, shared columns are compared normally. An added column is compared with the value the `ADD COLUMN` gives existing rows.

Keys are copied as they are. If the same setting has a different `id` in each environment, matching on `id` pairs the wrong rows. A natural `key`, such as a name or code, fixes the pairing, but version 1 does not translate foreign keys that point to those IDs. It stops if any do.

The key is the primary key, or a unique index on non-null columns, or the configured `key`. For a table with none of these:

| `no_key` | Result |
| --- | --- |
| `error` | Stop and list the tables |
| `skip` | Leave the data alone and report it |
| `replace` | Delete all rows and reload; needs `delete` to be allowed |

### Applying data changes without blocking

Row changes run as inserts, then updates, then deletes. Inserts go parents first and deletes go children first, so foreign keys hold at every step. No constraint is dropped and no trigger is disabled.

| Case | Handling with `locks: none` |
| --- | --- |
| Child rows move to another parent before the old one is deleted | The update runs first, so `ON DELETE CASCADE` has nothing to remove |
| Foreign keys form a cycle | The affected inserts or deletes go into one statement; PostgreSQL checks the keys when it ends |
| A new row reuses a unique value from a row being deleted | The old row is deleted first, if no kept row still points to it |
| Two kept rows swap a unique value | Stop with code 3; `locks: any` drops and rebuilds the constraint |
| Triggers on the target | They fire as for any other write, and are listed in the report |
| Tables outside the selection cascade from a deleted row | Stop and list them, unless `cascade` is allowed |

Target triggers can change the result, for example by setting `updated_at`. List such columns under `ignore_columns`, or set `target_triggers: disable`, which needs `locks: brief`.

Every update and delete also checks the old values and the row count. If someone edited a row after the diff was made, the script stops and changes nothing:

```sql
DO $$
DECLARE n bigint;
BEGIN
  UPDATE app.config_rules t SET enabled = v.new_enabled
  FROM (VALUES (4, true, false)) AS v(id, old_enabled, new_enabled)
  WHERE t.id = v.id AND t.enabled IS NOT DISTINCT FROM v.old_enabled;
  GET DIAGNOSTICS n = ROW_COUNT;
  IF n <> 1 THEN
    RAISE EXCEPTION 'app.config_rules: expected 1 update, got %', n;
  END IF;
END $$;
```

## Safety and security

The default behaviour is to stop and explain, not to write a script that loses data or blocks other sessions.

### Locks on the target

Loading an export touches only new objects, so locks matter only for `diff`.

| `locks` | Allows | Effect on other sessions |
| --- | --- | --- |
| `none` (default) | Row changes, new objects, concurrent index builds | Reads continue. Writes continue, except to the rows being changed |
| `brief` | Quick changes to existing tables and views, such as adding a column | Reads and writes wait for a moment |
| `any` | Changes that scan or rewrite a table | Reads and writes can wait for the whole run |

No tool can change rows with no locks at all. PostgreSQL holds the changed rows until the transaction ends, so another session writing to one of those rows waits. Rows referenced by new or changed foreign keys also can’t be deleted until then.

A diff that needs a higher level writes only the report. It names each change and the level it needs.

All scripts set `lock_timeout` to 2 seconds, configurable. A script that cannot get a lock stops and rolls back instead of making others queue behind it.

### Destructive changes

If a diff needs a change that isn’t allowed, it writes only `report.md` and exits with code 3. It never writes a partial script, because that would leave the target neither old nor aligned.

| Class | Covers |
| --- | --- |
| `drop` | Removing tables, columns, types, views, functions or sequences |
| `delete` | Deleting rows, including full table replacement |
| `cascade` | Deletes that also change rows in tables outside the selection |
| `rewrite` | Column type changes, which can lose precision |

### Credentials and data

- Take passwords from the hidden prompt, the `PGSCRAPE_*_PASSWORD` variables, the input file or `.pgpass`, as described under Usernames and passwords. Pass them to child processes through the environment, never as arguments.
- Never write connection credentials to logs, reports or the manifest.
- Configuration tables often hold API keys and passwords. The SQL files, `state/` and `report.md` all contain real values, so check them before committing to Git.
- `redact_columns` in the configuration hides chosen columns in the report. They remain in the SQL and state files, because the copy needs them.
- Create output folders with mode `0700`.
- Treat generated SQL as code. It contains function bodies from the source, so review it before running it with high privileges.

### Required privileges

| Where | Needs |
| --- | --- |
| Source, live baseline | `CONNECT`, `USAGE` on schemas, `SELECT` on tables and sequences, and no row-level security filtering |
| New target | `CREATE` on the database, plus rights to create any extensions |
| Diff target, row changes only | `SELECT`, `INSERT`, `UPDATE`, `DELETE` on the changed tables, and `UPDATE` on their sequences |
| Diff target, structure changes | Ownership of the changed objects |

### Failures

- Write to a temporary folder and rename it on success, so an incomplete folder never looks finished.
- Refuse a non-empty `output` folder unless `--force` is given.
- `apply` checks file checksums, prints the target and planned changes, then asks for confirmation unless `--yes` is given.

## Project structure and tech stack

### Code layout

One Maven project, with a package for each part:

```text
src/main/java/com/bakalis/pgscrape/
  cli/          commands and run-time switches
  config/       input file, --set overrides, validation, JSON Schema
  catalog/      catalog queries, typed model, JSON form
  selection/    patterns, related-object lookup, dependencies
  snapshot/     read-only snapshot shared with pg_dump
  structure/    pg_dump and pg_restore wrapper, archive list filter
  data/         row reading, row limit, comparison, SQL values
  diff/         row comparison, order of row changes, SQL files, report
  schemadiff/   model comparison, DDL generation, lock levels, renames
  script/       file layout, transactions, checks, report
  state/        read and write state folders
src/test/java/  unit tests, and round trips against real databases
packaging/      container image and smoke test
```

| Need | Library |
| --- | --- |
| PostgreSQL connection | [pgJDBC](https://jdbc.postgresql.org/) |
| Commands and help text | [picocli](https://picocli.info/) |
| Input file, with line numbers for errors | SnakeYAML Engine |
| Checking the input file | A JSON Schema validator |
| State files and manifest | Jackson |
| Tests | JUnit and Testcontainers |

No application framework or object mapper is needed. The tool runs one job and exits, and its queries are written by hand.

### Using JDBC safely

- **Read passwords with** **`Console.readPassword`**, which turns off echo and returns a `char[]` that can be cleared after use. First check `Console.isTerminal()`, so an unattended run fails instead of waiting.
- **Read values as text in SQL**, with `column::text`. Otherwise the driver converts some types itself, and the result can differ from PostgreSQL’s own text form.
- **Set session options explicitly.** The driver takes the session time zone from the Java process, so set `TimeZone` and the other formats after every connect.
- **Hold one plain connection for the snapshot**, with auto-commit off, until `pg_dump` finishes. Don’t use a connection pool.
- **Start** **`pg_dump`** **with** **`ProcessBuilder`** and a list of arguments, never a shell string. Pass the password through the child’s environment, add `--no-password` so it never asks again, and read output and errors at the same time so neither blocks.
- **Use** **`CopyManager`** only when `output.format` is `copy`.

### Packaging

| Form | Needs on the machine | When |
| --- | --- | --- |
| Container image with Java and the PostgreSQL 19 client tools | Docker or similar | Recommended for CI and shared use |
| Runnable JAR | Java 25, `pg_dump`, `pg_restore`, and `psql` unless `single_file` is on | Development and existing Java servers |
| Native executable built with GraalVM | The PostgreSQL client tools | Optional, after version 1 |

The container image also avoids a `pg_dump` older than the source server. [picocli supports native executables](https://picocli.info/), but the other libraries would need checking first.

## Testing and acceptance

The main test is a round trip: generate, apply, then diff again and expect nothing. It checks the result rather than the SQL text.

- **Export:** export A, load it into an empty database B, and expect `diff A B` to be empty.
- **Diff:** diff A against B, apply it to B, and expect `diff A B` to be empty.
- **State folder:** repeat the diff test with B’s state folder in place of B.
- **Independent check:** after each round trip, also compare `pg_dump` output of A and B. This catches objects the catalog reader misses, which a self-diff cannot.

Run these on PostgreSQL 15 to 19, over hand-written cases and randomly generated pairs of schemas.

### Acceptance criteria

| Criterion | Covers |
| --- | --- |
| Selecting two schemas exports both and nothing else, apart from reported dependencies | R1 |
| A single table using an enum, a function default and a sequence loads into an empty database | R2, R4 |
| Structure-only output contains no rows; `data.tables` adds rows for the named tables alone | R3 |
| Export and diff round trips are empty on every supported version | R4, R5 |
| Rows written to two related tables during an export never leave orphans in the output | R6 |
| Two runs on an unchanged source differ only in run time and `\restrict` keys | R7 |
| An unsupported object difference appears in the report and returns code 4 | R8 |
| `inspect` finds a view that reads a table only through another view | R9 |
| With nothing on under `include`, output has no views, triggers, indexes or foreign keys, and the report counts each | R10 |
| Turning on one setting adds only that kind and what it requires | R10 |
| During a default diff, a second session reads every table and writes to unaffected rows without waiting | R11 |
| A change needing `brief` returns code 3 and writes no SQL under the default | R11 |
| A table one row above the limit returns code 5 and writes no files | R12 |
| A row edited after the diff was made stops the script, with nothing changed | Diff |
| Circular foreign keys, moved children and reused unique values apply under `locks: none` | Diff |
| A misspelled setting returns code 2 with its line number, and no connection is opened | R13 |
| A test database holding one object of every kind round-trips with its setting on, and is listed in the report with it off | R14 |
| With default settings, no password from a user mapping or subscription appears in any output file | Safety |
| A typed password never appears on screen, in the process list, or in any log or output file | R15 |
| With no terminal and no stored password, the run returns code 2 without waiting | R15 |

### Already tested

The riskiest techniques were tried on PostgreSQL 16.16 with small test schemas. These worked:

- Filtering a `pg_dump` archive by object ID and loading the result into an empty database
- `pg_dump --snapshot` ignoring a table created after the snapshot was taken
- `pg_dump` finishing while another session held uncommitted writes on a table
- Finding views, the columns they read, and triggers from the system catalogs
- Inserting and deleting rows across a foreign key cycle with one statement
- Moving a child row, then deleting its old parent, without the cascade removing the child
- Restoring rules, aggregates, operators, casts, types, collations, text search, foreign data, publications, a subscription, an event trigger, policies and default privileges, with a matching dump afterwards
- Extracting separate drop and create statements for nine of those kinds from the archive

The data changes took only `ROW SHARE` and `ROW EXCLUSIVE` table locks, which do not block reads or ordinary writes. By comparison, dropping a foreign key took `ACCESS EXCLUSIVE` on both tables, which is why the default avoids it.

PostgreSQL also rejected a plain update that swapped unique values, and a new enum value used in its own transaction. The design handles both. Other versions, partitions, the Java driver and a second session writing during a full diff have not been tested.

## Milestones

Milestones 1 to 3 cover the main use case: copying configuration tables and keeping them aligned without blocking. Schema diff is the hardest part and comes after. Sizes are relative, not time estimates.

| # | Milestone | Delivers | Done when | Size |
| --- | --- | --- | --- | --- |
| 0 | Skeleton | `pom.xml` with pinned dependencies, picocli entry point with every command stubbed, Spotless, `.gitattributes`, the documents | `mvn verify` passes; `pgscrape --help` lists every command | S |
| 1 | Lookup and structure | Input file, `init`, `inspect`, selection, `include` settings, dependencies, archive filter for every kind, secret redaction, `run.sql` | A table and its chosen related objects load into an empty database | M |
| 2 | Data export | Row limit, `INSERT` output, sequences, state folder | Export round trip is clean under concurrent writes | S |
| 3 | Data diff | Row comparison, non-blocking scripts, drift checks, report, `apply`, `verify` | Data round trip is clean and a second session never waits | M |
| 4 | Schema diff: tables | Tables, columns, constraints, indexes, sequences, enums, lock levels | Diff round trip is clean for these objects | L |
| 5 | Schema diff: the rest | Views, functions, triggers, policies, partitions, domains, grants; whole replacement for all other kinds | Random schema tests pass on versions 15 to 19 | L |
| 6 | Release | Container image, runnable JAR and documentation | All acceptance criteria pass | S |

The plan was to try `pg-delta` before milestone 4. On 29 December 2026 you decided to build without it.

### Main risks

| Risk | Response |
| --- | --- |
| Schema diff has many edge cases | A fixed object list, a report for everything else, and random round-trip tests |
| IDs differ between environments | Stop when a natural key would leave foreign keys pointing at the wrong rows |
| Secrets in configuration tables reach Git | Warning in the report; redaction there; masking considered later |
| A triggered function on the target does something unexpected | List every trigger that will fire before `apply` asks for confirmation |
| New major versions change the catalogs | Refuse unknown versions; add each one with its own test run |

## Missing information

Each entry has a default that the agent implements until the user answers. MISSING-01 to 05 are the open questions of the original spec.

| ID | Missing | Default until answered | Changes if different | Answered by | Needed by milestone |
| --- | --- | --- | --- | --- | --- |
| MISSING-01 | Do configuration rows have the same IDs in every environment? Answered on 29 December 2026: yes | Yes | ID translation moves into milestone 3 | User | 3 |
| MISSING-02 | Do configuration tables hold secrets? | Possibly, and they are copied | Masking or skipping columns would move into version 1 | User | 2 |
| MISSING-03 | Is 100,000 rows a sensible limit? | Yes | The default of `max_rows` | User | 2 |
| MISSING-04 | Which PostgreSQL versions do you run? | 15 to 19 | The test matrix and catalog queries | User | 1 |
| MISSING-05 | Which Java version can you use? | Java 25 | Little; the design also works on Java 21 and 17, where the terminal check is `System.console()` returning null | User | 0 |
| MISSING-06 | CI system | None is set up; `mvn verify` runs locally | Where the tests on PostgreSQL 15 to 19 run | User | 5 |
| MISSING-07 | Where the container image and JAR are published | Built locally only | The release steps | User | 6 |

## Implementation log

Where the code settles or departs from the text above.

### Milestone 0 (2026-12-29)

- **Names:** Maven coordinates are `com.bakalis.pgscrape:pgscrape`, with the same kind of groupId as wfstack. The Java package root is `pgscrape`, as in *Code layout*.
- **Java:** compiled with `--release 25`. Running the JAR needs Java 25 or newer.
- **Dependencies:** only those in use are in `pom.xml`. The others are added by the milestone that needs them.
- **Commands that are not built yet** stop with code 1 and name their milestone.
- **Bad command-line usage** returns code 2, which is picocli's default and matches *Exit codes*.

### Milestone 1 (2026-12-29)

- **Client tools:** taken from the `PATH`, or from the folder in `PGSCRAPE_PG_BIN`.
- **Views in other schemas** that read a selected table count as related, so `views` copies them too, unless their schema is under `exclude_schemas`.
- **Missing tables:** any optional object that needs a table outside the selection is left out and reported, not only views. `expand_views` adds tables for views alone. A table under `exclude_tables` is never added that way.
- **What a selected table itself needs,** such as an inheritance parent, is always added, with structure only.
- **Checks on `pg_dump`:** if an object of the selection is not in the archive, the run stops. This caught two kinds of internal object during development.
- **Schemas or whole database:** the dump covers the whole database only if the selection has a cast or an object that belongs to no schema.
- **Order of the SQL:** `pg_restore --list` ignores `--section`, so the first index, constraint or similar entry starts file 40.
- **User mappings** have no ID and no dependencies in the list, so they are matched by role and server.
- **Redaction:** in a user mapping, every option is hidden except known harmless ones such as `user`, because each wrapper names its own. A connection string that cannot be read is replaced whole. The entries that can hold a secret are fetched from the archive apart, so no other SQL is rewritten.
- **PostgreSQL 15 subscriptions:** `pg_dump` adds `run_as_owner = true`, which PostgreSQL 15 does not know. It is removed for such sources, with a warning.
- **Roles** are created with `LOGIN` and `INHERIT` as on the source. Stronger rights and memberships are listed as warnings.
- **Structure changed during the run:** the row versions of the selected objects are compared on a second connection after the dump. After three tries, the run stops.
- **Address parameters:** `sslmode`, `sslrootcert`, `sslcert` and `sslkey`; others are errors.
- **Patterns:** a selected pattern or an `exclude_tables` pattern that matches nothing is an error with code 2.
- **Integration tests** use Testcontainers, and `psql` and `pg_dump` from this machine.

### Milestone 2 (2026-12-29)

- **Row limit:** a table whose estimate is more than twice the limit is refused without reading it, unless it has a `where` filter. The limit counts a partitioned table as a whole.
- **Settings under `tables`** for a partitioned table also apply to its partitions.
- **Foreign keys** are checked before rows are read, if `foreign_keys` is on: a copied row that refers to a row that is not copied stops the run with code 1.
- **Sequences** are written only if `data.tables` is set, and then for every copied sequence. They are read after the rows, so a copied row never has a number the sequence has yet to reach.
- **Row counts** are checked in `90_verify.sql` inside the main transaction, so a mismatch undoes the load.
- **`select.structure: false`** loads into existing tables, which must be empty. If foreign keys form a cycle there, the report warns that loading can fail.
- **`output.format: copy`** cannot go with `single_file`, because only `psql` can run it.
- **Large objects** keep their OIDs. The file `25_large_objects.sql` creates them, and fails if the target already uses one of the OIDs.
- **File names of tables** encode capitals and special characters, such as `%41` for `A`, because some systems do not tell `A` from `a`.
- **State folder:** `catalog.json` has a `format` number, 4 since milestone 5, so folders of older builds need a new export. Passwords in `definitions.json` are always redacted, also with `secrets: keep`.
- **The source connection** is read-only by default in every transaction, because a `where` filter is SQL from the input file.

### Milestone 3 (2026-12-29)

- **Order:** a row change must wait if it needs a row that another brings, or a unique value that another frees. Changes of the same kind and table share a statement where they can. Rows that need each other in a circle always do. If a circle includes a unique value, no order works, and `locks: any` rebuilds that constraint or index.
- **Shifted values**, such as a sort order in which every row moves up by one, take one statement for each row.
- **Deferrable constraints** are deferred until all rows have changed.
- **Foreign keys on the baseline** all count, also those that are not selected. `00_preflight.sql` looks for others that would change more rows, because a folder cannot know them and a database can get new ones.
- **`cascade`** is needed as soon as such a foreign key exists, whether or not rows use it now.
- **`90_verify.sql`** checks the new and changed rows by checksum, not the whole table, since others may be working in it. It stops the script if a trigger changed a value.
- **Unique indexes on expressions or part of the rows** cannot be ordered. The report warns, and a clash stops the script.
- **Filtered tables:** a row that is new to the selection but already on the baseline is updated. One that no longer matches the filter is deleted, if that is allowed.
- **Sequences** stay raised if a script fails after that, because PostgreSQL does not undo it. That is harmless.
- **Large objects** are changed in place. Those that no row refers to any more are left, and the report says so.
- **`target_triggers: disable`** remembers how each trigger was enabled and restores that.
- **`apply`** runs `psql`, checks every file against the manifest first, and refuses a target with the address of the source.
- **Speed:** 100,000 rows with 50,000 changes compared in 2 seconds and applied in 17. Deleting rows is slow if a foreign key that refers to them has no index.

### Milestone 4 (2026-12-29)

- **Code:** `schemadiff/SchemaDiff` finds the changes and writes their SQL. `SchemaScripts` puts it in order, and `CreatedSql` takes new objects from the archive of `pg_dump`. Each `Change` carries its lock level, so there is no package for locks.
- **Order in file 10:** renames, drops, new objects that do not need a changed table, changes to tables, the rest of the new objects. New constraints, foreign keys and triggers follow the rows, in file 40.
- **Rows and changed columns:** PostgreSQL itself works out what old values become, with the same cast as `ALTER COLUMN TYPE`, on the baseline or else on the source. If a value does not convert, the diff stops with code 4.
- **`rewrite`** is not needed where the new type holds every old value, such as `integer` to `bigint` or a longer `varchar`. A longer `varchar`, or `varchar` to `text`, needs only `locks: brief`.
- **New columns with a default that is no constant** get their values from the source if all rows of the table are copied. If a filter leaves rows out, or the column is under `ignore_columns`, the diff stops. Tables without copied rows get what the default gives, with `locks: any`.
- **Changed constraints** are dropped and added again. Foreign keys that rely on a changed key or column type are made anew.
- **Unique indexes** of tables with copied rows are dropped inside the transaction, because the new rows may not fit the old index. That needs `locks: brief`.
- **An index that fails in file 60** leaves the rest of the changes in place. `apply` says so, and the next diff with the target as the baseline builds it again.
- **Preflight** compares the names, types and `NOT NULL` of the columns of every table that changes, and the values of every enum that gets new ones. It does not look at defaults, constraints or existing indexes.
- **Renames** apply where the baseline still has the old name, so they can stay in the input file. Settings under `tables` use the new names. Owned sequences are renamed by pgscrape; constraints and indexes count as different if their names do.
- **`scratch`** must be another server than the source. pgscrape creates one database there for each side, one after the other, and drops it, also after an error. If the process is killed, a database called `pgscrape_...` can stay. Roles are never created, so policies, user mappings, subscriptions, default privileges and extension versions are compared as each server writes them.
- **Kinds that are off:** an object that was only there because another needed it stays on the baseline, and the report says so.

### Milestone 5 (2026-12-29)

- **Code:** `schemadiff/ObjectDiff` compares all other kinds. `PropertyDiff` runs last, for comments, labels, owners, tablespaces, grants and database settings. `state/RestReader` reads what both need.
- **What relies on a change** goes first and comes back after it: views on views, triggers, policies, the indexes of a materialized view. The report has a line for each: "is made anew, because what it relies on changes". If something outside the selection is in the way, the diff stops and names it.
- **Made anew, but not compared:** owner, grants and comments that are off under `include` are put back as the baseline had them. A tablespace is not; the report says so.
- **`CREATE OR REPLACE`** is used for functions and views where PostgreSQL allows it, so nothing that uses them has to go.
- **Functions that go** are dropped last. If the source has another function with that name, the old one is renamed first, because calls in new views could otherwise find it.
- **Generated columns** are dropped and added again if a column they are made of gets another type. Their values are worked out again, so this is not destructive.
- **New columns with a domain that has a default** get that default in existing rows, as PostgreSQL does.
- **Partitions:** a new one is created with its indexes and then attached. Without a default partition and foreign keys, that needs no locks. One with another bound is made anew if all its rows are copied, and otherwise detached and attached again, with the rows it has.
- **Foreign keys to a partitioned table** are made anew if one of its partitions goes.
- **Grants:** all `REVOKE` come before all `GRANT`, because revoking a right on a table also takes it from the columns. A new object loses what the target's default privileges gave it, if `privileges` is on.
- **Preflight** also stops if a function, view or other object that changes is not defined as it was when the diff was made.
- **Order of columns** in extended statistics and publications is ignored, because PostgreSQL writes it in the order of the table.
- **Existing materialized views** are not refreshed when their rows change; new and replaced ones are.
- **Not possible, with code 4:** a type, collation or function in use that has to be replaced, a changed subscription, an extension with another version while `extensions` is on, and a filtered partition that moves to another table.
- **After `renames`,** a view that reads a renamed column is written again with the same meaning.

### Milestone 6 (2026-12-30)

- **Image:** Alpine 3.25 with its own packages for Java 25 and the PostgreSQL 19 client tools, 96 MB to download. The base is pinned by digest; the packages are the latest of that Alpine release when the image is built. It runs as a normal user, and holds the same JAR that is released.
- **Smoke test:** `packaging/smoke-test.sh` does all steps of `SMOKE-TEST.md`. It types the password at a real terminal and records the process list meanwhile, which the last open acceptance criterion needed.
- **The same on every system:** files have `\n` at line ends, and numbers and capitals do not follow the language of the computer. `pg_restore` writes to a file, not to its output, where Windows could change line ends. Errors of `psql` are recognised by their place, because the word for "error" is translated.
- **Windows:** the password file is `%APPDATA%\postgresql\pgpass.conf`. The output folder gets an access list with only its owner. Schema names go to `pg_dump` as patterns without quotes, because Windows programs lose those; that can dump more schemas, and the filter removes them again.
- **How that is tested without Windows:** a file system in memory that behaves like that of Windows, and a smoke test step in which Java is told that it runs on Windows, in Arabic and with `\r\n`. It has to write the same files. Not covered: the real `pg_dump`, `pg_restore` and `psql` for Windows, the password prompt there, and real access lists.
- **Text order:** the integration tests compare databases that sort text differently, as servers on two systems can.
- **Fixed from milestone 5:** a view that changed and also had to be made anew lost its grants and comments. A random pair found it.
- **Exclusions:** `data.exclude_tables` is the counterpart of `data.tables`, as `exclude_schemas` and `exclude_tables` are for `select`. An exclusion always wins, also over `select.tables`, `outside_foreign_keys` and `expand_views`. Only a table that a selected one is built on, by inheritance or as a partition, still comes along, without rows and with a warning. A renamed table is excluded under both names, and an exclusion that matches only the old name is an error.
- **Large tables:** the question about tables above `max_rows` is asked with no transaction open, and the run then starts again. On the source it comes before `pg_dump`; on a baseline after it, because a filter can use renamed columns. Running out of memory ends with code 1 and leaves no files.
- **Streaming:** only for tables above `max_rows` that were allowed. Their rows go in portions from the database to a temporary file, and from there to the SQL and the state. Checksums are computed while writing, and `apply` reads files line by line. The temporary folder is for this user only and is deleted on Ctrl-C as well.
- **Comparing large tables:** the rows of both sides are split into files by a hash of their key, so rows with the same key meet in the same pair of files, and one pair at a time is in memory. That needs no common sort order, which two servers may not have. Without a key, the hash is of the whole row. The changes are then put back in the order of the tables. Only rows that differ stay in memory, because they have to be ordered for foreign keys.
- **Also for large tables:** the check whether a foreign key finds its row, converting old rows to a new type, looking up rows outside a filter, and a state folder as the baseline, whose rows stay in their files above `max_rows`.
- **Both ways give the same files.** Tests compare them, and `-Dpg.large=true` runs all integration tests with every table treated as large.
- **Measured** with 128 MB of memory and 3 million rows (312 MB) on each side: `export` 20 seconds, `diff` 29, `verify` 25, `apply` of a full export 10.
- **Not streamed:** large objects.
- **Logins in the input file** (2027-01-01, added on request): see *Usernames and passwords*. `manifest.json` leaves out everything under the four connections.
- **`.env`** (2027-01-02, added on request): read from the folder of the input file, as all other paths are. Real variables win. It is not passed on to `pg_dump` or `psql`. Messages about it name the line, never the value.
- **Role mappings** (2027-01-01, added on request): the other names are put in while the source is read. Queries write `pgscrape_role(oid)`, which `Snapshot` replaces, and `RoleRenamer` changes the SQL of `pg_dump` only where its grammar names a role. So everything after that, also the state folder, only knows the names of the target. The baseline is never mapped. A test makes the same diff and export with and without other names and compares the files.
- **Published:** nowhere. MISSING-07 is not answered, so both are only built locally.

Where each acceptance criterion is tested, in the order of the table above:

| Criterion | Test |
| --- | --- |
| Two schemas and nothing else | `ExportIT.twoSchemasBringNothingElse` |
| A single table with what it needs | `ExportIT.aTableAloneBringsOnlyWhatItNeeds` |
| Rows only for the named tables | `DataExportIT.onlyTheNamedTablesHaveRows` |
| Round trips | `ExportIT`, `DataExportIT`, `DiffIT`, `SchemaDiffIT`, `ObjectDiffIT`, `RandomDiffIT` |
| No orphans while others write | `DataExportIT.exportsStayConsistentWhileOthersWrite` |
| Two runs, same files | `ExportIT.twoRunsWriteTheSameFiles` |
| Unsupported difference, code 4 | `SchemaDiffIT.whatIsNotPossibleIsNamed` |
| A view through another view | `ExportIT.inspectFindsIndirectViews` |
| Kinds that are off are counted | `ExportIT.aTableAloneBringsOnlyWhatItNeeds` |
| One setting adds one kind | `ExportIT.eachSettingAloneLoads` |
| Nobody waits during a default diff | `DiffIT.aSecondSessionNeverWaits`, `withoutLocksOthersReadAndWriteAllTheTime` in `SchemaDiffIT` and `ObjectDiffIT` |
| `brief` is needed, code 3 | `SchemaDiffIT.whatIsNotAllowedIsNamed` |
| Above the limit, code 5 | `DataExportIT.aTableAboveTheLimitReturnsFiveAndWritesNothing` |
| An edit after the diff | `DiffIT.anEditAfterTheDiffStopsTheScript` |
| Cycles, moved children, reused values | `ChangeOrderTest`, `DiffIT.randomRowsAlwaysFindAnOrder` |
| A misspelled setting | `ConfigLoaderTest.misspelledSettingNamesItsLine`, smoke test step 3 |
| Every kind of object | `ExportIT.everyKindRoundTrips` |
| No password from a user mapping or subscription | `ExportIT.everyKindRoundTrips`, `SecretRedactorTest` |
| A typed password appears nowhere | Smoke test steps 4, 5 and 18 |
| No terminal, code 2 | `PgscrapeCommandTest.withoutATerminalOrPasswordItReturnsTwo`, smoke test step 17 |

## Sources

- [pg_dump, PostgreSQL 18 documentation](https://www.postgresql.org/docs/18/app-pgdump.html)
- [Declarative Schemas 2.0 with pg-delta, Supabase](https://supabase.com/blog/declarative-schemas-2-0-pg-delta)
- [pg-schema-diff documentation index](https://docsearch.algolia.com/mcp/docs/repo/stripe/pg-schema-diff)
- [pgschema documentation index](https://docsearch.algolia.com/mcp/docs/repo/pgplex/pgschema)
- [PostgreSQL 19 release notes](https://www.postgresql.org/docs/19/release-19.html)
- [Oracle Java SE support roadmap](https://oracle.com/java/technologies/java-se-support-roadmap.html)
- [pgJDBC](https://jdbc.postgresql.org/)
- [picocli user manual](https://picocli.info/)
