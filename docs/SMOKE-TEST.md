# Releases and smoke test

## Making a release

1. Set the version in `pom.xml`, and in `README.md`, `MANUAL.md` and `CLAUDE.md`.
2. Copy or clone the project to a new folder, where no editor compiles into `target/`.
3. There, run `mvn verify`, then the integration tests (see `CLAUDE.md`).
4. Run `packaging/build-image.sh`. For the other kind of CPU, add `--platform linux/amd64` or
   `linux/arm64`; it replaces the image of the same version.
5. Run `packaging/smoke-test.sh jar` and `packaging/smoke-test.sh image`. A second argument sets the
   PostgreSQL version. Add the result below.

Where the JAR and the image are published is not decided (MISSING-07 in [DESIGN.md](DESIGN.md)).

## Smoke test

`packaging/smoke-test.sh` does these steps with the released JAR or image. It needs Docker and `expect`.
On Windows, run it in WSL for the image, and do the steps by hand for the JAR, except 16.

By hand, prepare two empty PostgreSQL databases, A and B. In A, create a schema `app` with a small
configuration table that has a primary key, an index, a trigger and a view.

| # | Do | Expect |
| --- | --- | --- |
| 1 | `pgscrape --version` | The version being released |
| 2 | `pgscrape init job.yaml`, then set the source, selection and data tables | A file with every option explained |
| 3 | Misspell a setting, then `pgscrape inspect job.yaml` | The line number, code 2, no password prompt |
| 4 | Correct it, then `pgscrape inspect job.yaml --username alice` | A hidden password prompt; the view, trigger and index |
| 5 | `pgscrape export job.yaml --username alice` | An output folder; the kinds that are off are counted in `report.md` |
| 6 | Load `run.sql` into B with `psql` | No errors |
| 7 | Set B as baseline and target, use a new folder, `pgscrape diff` | Nothing differs, code 0 |
| 8 | Change a row in A, then `pgscrape diff` | One update, with old and new values |
| 9 | `pgscrape apply`, then `pgscrape verify` | A confirmation; then code 0 |
| 10 | Delete a row in A, then `pgscrape diff` with a new folder | Only `report.md` and `manifest.json`, code 3 |
| 11 | The same with `--force --set diff.allow_destructive=delete` | One delete |
| 12 | Edit that row in B, then `pgscrape apply` | It stops; B is unchanged |
| 13 | In A, add a column and an index, then `pgscrape diff` | Code 3; the report names `diff.locks: brief` |
| 14 | The same with `--force --set diff.locks=brief`, then `apply` and `verify` | The column and index in B; code 0 |
| 15 | In A, change the view and the type of a column it reads, then the same with `locks=any` and `allow_destructive=rewrite` | The view is made anew; code 0 |
| 16 | `pgscrape export` twice, the second time with `JAVA_TOOL_OPTIONS` naming another system, language and line end | The same files |
| 17 | `pgscrape export` without a terminal or a stored password | Code 2, without waiting |
| 18 | Search the output folders for the password | Not found |

| Date | Version | OS, PostgreSQL | Result |
| --- | --- | --- | --- |
| 2026-12-30 | 0.1.0, JAR | macOS on ARM, PostgreSQL 17 | Passed |
| 2026-12-30 | 0.1.0, image for ARM | Docker on macOS, PostgreSQL 19 | Passed |
| 2026-12-30 | 0.1.0, image for Intel, emulated | Docker on macOS, PostgreSQL 16 | Passed |
