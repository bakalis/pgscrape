# pgscrape

Java 25 CLI that copies configuration tables, and the structure around them, between PostgreSQL
databases as SQL files. The build spec is `docs/DESIGN.md`. Read the relevant section before changing
a package.

## Commands

- Build, format check and all tests: `mvn verify`
- One test class: `mvn test -Dtest=PgscrapeCommandTest`
- Integration tests, `ExportIT`, `DataExportIT`, `DiffIT`, `SchemaDiffIT`, `ObjectDiffIT` and `RandomDiffIT` (need Docker and the PostgreSQL client tools; about eight minutes per version when all run at once):
  `PGSCRAPE_PG_BIN=/opt/homebrew/opt/libpq/bin mvn test -Dtest='*IT' -Dpg.versions=17`.
  Without `pg.versions` it runs 15 to 19. To run versions at the same time, give each a copy of the
  project: they would overwrite each other's `target/`.
- Integration tests with every table treated as too large for the memory: add `-Dpg.large=true`
- More random schemas, or one that failed: `mvn test -Dtest=RandomDiffIT -Dpg.versions=17 -Dpg.seeds=1-200`
- Container image, after `mvn verify`: `packaging/build-image.sh`
- Smoke test of a release: `packaging/smoke-test.sh jar` and `packaging/smoke-test.sh image`, about a minute each
- Fix formatting: `mvn spotless:apply`
- Run (Java 25+): `java -jar target/pgscrape-0.1.0-all.jar --help`

## Rules

- Build milestones strictly in order; each must meet its "Done when" before the next starts.
- Never invent a value for a `MISSING-xx` fact. Use the default in the design and leave a
  `TODO(MISSING-xx)` comment.
- Only `apply` writes to a database, apart from temporary databases on `scratch`. The source is
  read-only, always.
- Passwords never reach a command line, log, report, manifest or state folder. The input file may hold them.
- A query that reads the name of a role uses `pgscrape_role(oid)`, so that `role_mappings` works; `Snapshot.plain` turns it into normal SQL for files.
- Never skip an object silently: copy it or name it in the report.
- A new kind of object needs a place in `Kind`, `CatalogReader`, `ArchiveEntry` and
  `src/test/resources/every-kind.sql`.
- Rows of a table can be `LargeRows`, which are read from a file each time: go through them once, and never collect them.
- A new way to change rows needs a case in `ChangeOrderTest` and `DiffIT`: order, drift and locks.
- A new way to change a table needs a `Case` in `SchemaDiffIT`, and any other object one in `ObjectDiffIT`, with
  its lock level and what is lost. Add it to `RandomSchema` too if it can meet other changes.
- Identical input gives byte-identical files: fixed order, and timestamps only in `manifest.json`.
- Files must be the same on every operating system and in every language: `\n`, no default locale or charset, and
  `COLLATE "C"` for text that is sorted in SQL and compared.
- User-facing failures are `PgscrapeException`, with the exit code from the design.
- Pin a new dependency to its latest stable release when a milestone first needs it.

## Status

- Milestone 0: done 2026-12-29.
- Milestone 1: done 2026-12-29, tested with `ExportIT` on PostgreSQL 15 to 19. Not yet run on a real
  database.
- Milestone 2: done 2026-12-29, tested with `DataExportIT` on PostgreSQL 15 to 19, also while other
  sessions write. `export` now copies rows and writes the state folder.
- Milestone 3: done 2026-12-29, tested with `DiffIT` on PostgreSQL 15 to 19. IDs are the same in every environment (MISSING-01).
- Milestone 4: done 2026-12-29, tested with `SchemaDiffIT` on PostgreSQL 15 to 19. Built without
  `pg-delta`, as the user decided. Not yet run on real schemas.
- Milestone 5: done 2026-12-29, tested with `ObjectDiffIT` and `RandomDiffIT` on PostgreSQL 15 to 19. Security labels
  are not tested.
- Milestone 6: done 2026-12-30. Version 0.1.0 as a JAR and a container image, built locally only (MISSING-07).
  Not yet run on a real database.

## Tips

- An editor that compiles into `target/` can break a Maven build with "Unresolved compilation problems". Build
  releases, and run long tests, in a clean copy.
- On the development Mac, `java` on the `PATH` is 23, which cannot run the JAR. Homebrew's
  `/opt/homebrew/opt/openjdk/bin/java` can; `mvn` already uses it.
- The PostgreSQL 19 client tools are in `/opt/homebrew/opt/libpq/bin`, not on the `PATH`.
