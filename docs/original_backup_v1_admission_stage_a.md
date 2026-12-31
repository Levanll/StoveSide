# Original-package backup v1 admission: Stage A (not wired)

This pure decoder is an independent admission boundary for the actual legacy
v1 wire emitted by BackupService's GsonBuilder().setPrettyPrinting().create().
It leaves BackupModels, BackupService, Room, DAO, repository, Settings,
manifest, updater, alarms, package/version and release paths unchanged.

- Decode only a copied byte array, strictly UTF-8, at most 8 MiB; the future
  caller must enforce this limit before buffering bytes. The pure decoder
  cannot bound the external provider or its IO. No BOM, duplicate decoded
  object key, comments, trailing material, coerced types, unknown fields,
  unpaired surrogate, noncanonical number or implicit default collections.
- Schema must be exactly 1, app exactly "stoveside", language exactly "zh" or
  "en"; nonnullable properties must be explicit. Gson omits nullable
  startedAt/dueAt/finishedAt; omitted and explicit null are accepted for those
  fields only. Values are preserved without trimming, truncation, remapping,
  sorting or time conversion. Nonblank names/title/label are required, NUL is
  rejected. Text is capped at 65,536 UTF-16 units per string. Total decoded row
  cap 20,000; object field/key, nesting, JSON value and array caps also apply.
- IDs must be positive Long values below Long.MAX_VALUE; order and duration
  are nonnegative exact Int, retaining gaps and input order. Recipe, template
  step and cook IDs are unique in their own global namespaces. Cook.recipeId
  must refer to a recipe in the same file. Order numbers are unique within
  each recipe/cook; historical CookStep.stepId is unique within each cook,
  **not** required to match a live template row because template editing
  replaces those rows. Timestamps are nonnegative exact Long; no inferred
  ordering from potentially changed wall clocks.
- Running cooks or running/pending child steps are explicitly not admitted.
  Done cook/step requires positive finishedAt; skipped step and archived cook
  preserve nullable history. Unknown states reject. No active-state downgrade,
  timer restart, alarm stop, implicit repair or interpretation of alarm safety.
- Explicit empty recipes plus empty cooks is a separate Empty result containing
  only metadata, never an Admitted replacement payload. Missing arrays,
  malformed and partial files cannot become Empty. Admission of nonempty
  v1 is not permission to replace a database. Failure emits only a fixed
  enum, not document content, path or exception.

## Deliberate legacy wire loss and future boundaries

The returned immutable nested lists contain typed BackupFile/Recipe/Step/Cook/
CookStep/Settings wire values, not actual Room entities. The v1 format does
not contain recipe isBuiltin/updatedAt, CookStep primary id, sqlite_sequence
or alarm preferences. No amount of decoding proves full backup, exact
restoration, actual signed upgrade, or preservation of omitted fields.
Existing imports may have created historical values not admitted by this
strict safety envelope. Rejection must not modify those files or source data;
never silently normalize them. Export remains unchanged in this stage.

A later integration must add a bounded provider reader, explicit owned second
consent (separate explicit Empty confirmation), source/owner expiry, coherent
snapshot and validated unique archival write/readback, protection against
current active or unknown timer/cook state, a verified transaction outcome
(without unconditional lossy fallback), UI error clarity and real synthetic
Room/SAF tests. This stage creates no call site, restore, import, timer,
snapshot, setting or permission operation. Original stable release remains
subject to these independent gates and signed same-package in-place QA.
