# AGENTS.md

## Project intent

CampusLife is a local-first personal campus-life information hub, not only a lecture recorder. It supports academic, campus, opportunity, document, planner, and personal information through a shared capture/inbox model.

## Before implementation

1. Read README.md, docs/DECISIONS.md, and the relevant documents under docs/. DECISIONS.md wins when documents disagree.
2. Check the related GitHub issue, its prerequisites (the `⛔ 선행` line at the top), and acceptance criteria.
3. Keep the single-user deployment in mind: one owner of the data, the Android phone, which has to work alone with no PC, no connection and no sign-in (D50). Backup is #312, Google sign-in #309, and the Windows hub program and iPadOS join the phone in #316.
4. Prefer incremental changes that preserve the end-to-end working path.
5. Define wire formats (blob upload, `capture.commit`, Item kinds, Locator, Mutation, changes feed) as JSON Schema in `packages/api-contracts` first, and verify every language against its golden fixtures; do not invent per-app schemas (D17).

## Architecture boundaries

- The phone is the only source of truth: the one owner device, with the Mutation applier, `change_seq` and the epoch (D50). It also captures. The app is the owner (D51): it has no pairing and no sync, and does everything but the backup without a network. Its only requests go to GitHub, for the backup and its restore (D60), through `github/GitHubHttp.kt`, to the hosts in `GitHubUrl.HOSTS`, and only after the user connected (D56). Ask `Repositories.standing()` before every upload.
- The owner's tables are `packages/api-contracts/owner/owner.sql` beside `ddl/client.sql`, and only the owner writes them. Its rules are `packages/api-contracts/owner/vectors`, which the Python and the Kotlin applier both have to answer; never edit a vector by hand.
- The owner may hold the only copy of the data. Nothing deletes an original or a row on the belief that another device or a backup has it; only the user's own delete or purge does. In the app every write of a row goes through `data/OwnerDevice.kt`, and an original goes only for a purge that wrote its sha256 into `purged_blob` (`OwnerDevice.finishPurges`), once no row names it. That no row names a file is no reason: rows can be lost with nothing said. Add no second place, and no reason such as "it was sent" or "it was backed up" (D51).
- The Windows hub program is frozen: it is the reference the owner vectors are recorded from. It remains the only AI orchestration host until #315 brings AI to the phone.
- iPadOS is the study/annotation client with its own Outbox. Until #316 it has nothing to connect to and only has to build.
- The agent binds to 127.0.0.1 only; `tailscale serve` terminates HTTPS. Admin operations (pairing approval, revoke) live on a separate localhost-only port that is never exposed through serve. Never authorize by source address.
- Each state has one owner (D1): seal and transfer state live on the client; processing state lives only in hub `ProcessingJob`; user data (Items, Relations, Tags, annotation layers, policies) changes only through Mutations. Do not add a status field to Capture or Attachment.
- Every write to user data, including the Windows local UI and local import, goes through the owner's Mutation applier. Conflicts are decided there by per-field compare-and-set (D18); a device that is not the owner carries no merge logic.
- Original bytes are stored once by sha256 (D2). There is no Document or CourseMaterialSet entity: revisions are new blobs linked by `supersedes`, and grouping is Relations to a LectureSession Item.
- AI output never creates Items directly. It produces immutable Artifacts and Suggestions; an Item exists only after the user accepts (D9, D10).
- Tailscale is private connectivity, not storage, message queue, or a guarantee that the laptop is awake.
- Do not add SFTP, FolderSync, or any second ingestion path. Product sync is blob-first upload (sha256 keyed, order-independent chunks) followed by `capture.commit`, with hashes, ACK, retries, resumability, and idempotency (D7).
- Clients send their base epoch in the `CampusLife-Epoch` request header on `GET /v1/changes` and `POST /v1/mutations`. On 409 `epoch_changed` (after a restore or migration) they clear the cache, resync from `since=0`, and resend their kept Mutations in their first order, which also re-uploads captures the hub no longer has (D24).
- Reminders are scheduled locally on each client from synced Item fields; the hub cannot push to phones (D19).
- AI provider integrations must sit behind provider interfaces.
- Original files are immutable by default; derived artifacts are versioned and reproducible.
- SQLite + local files on the owner device are the initial single-user persistence layer.
- Do not introduce a required always-on cloud backend or NAS.

## Privacy and safety

- Never commit API keys, tokens, personal files, real lecture recordings, student data, or real documents.
- `cloud_policy` is `blocked < local_only < cloud_allowed`. Do not send content to a cloud AI provider unless the effective policy, the minimum over all inputs, allows it. Every provider call goes through `ProviderGateway`, which also writes the audit log (D8).
- Recording and photography must be user-initiated and comply with school/instructor/participant policies.
- AI-extracted dates, assignments, announcements, and other state-changing data remain suggestions until the user confirms them.
- Do not add face recognition, voice identity recognition, attendance manipulation, or unauthorized school portal automation.

## Engineering expectations

- IDs are generator-created UUIDv4 and double as idempotency keys; ordering comes from the owner's `change_seq`. Processing jobs use `job_key` (D4).
- Preserve provenance from derived content to source files, pages, images, and audio time ranges using the single Locator schema. LLMs cite input ContentBlock ids only, and the hub validates them before converting to Locators (D13).
- Handle offline mode, retries, cancellation, partial files, and app/process restarts.
- Use the three time types (D11): `instant` in UTC for things that happened, `local_date` for all-day dates, `local_time_rule` with an IANA zone for timetables. Asia/Seoul is the initial display timezone. NFC-normalize stored and compared strings and keep the original.
- Avoid coupling domain logic to a specific UI, storage provider, or AI vendor.
- Add tests for failure paths as well as happy paths.
- Document configuration and user-visible data retention behavior.


- Test fixtures must be synthetic. Put them under `examples/` or a `fixtures/` directory (the owner vectors have their own place, `packages/api-contracts/owner/vectors`; the backup fixtures are made by `services/agent/tests/backup_fixtures.py`); `.gitignore` blocks media files everywhere else.

## Pull requests and history

- PRs land by **squash merge** (the default); merge commits and rebase merges are also allowed in this repository. The squash commit title is the PR title, so write the PR title as a Conventional Commit. `Closes #N` goes in a commit message or the PR body of the PR that finishes the issue.
- History inside a PR branch need not be tidy: add review fixes as new commits on top, catch up with the base by `git merge origin/main` (or a rebase), and avoid force-pushing a branch that is under review.
- Verify once at the PR HEAD: run the full test suite on the exact SHA you push, plus CI. Do not run the suite on every commit of the branch; while fixing, run only the failing tests and the tests the change touches.

## Multi-device requirements

- Treat the phone as the owner of the data (D50), not as the only UI client.
- Android, iPadOS, and Windows are first-class clients with separate device identities.
- Use a common versioned HTTPS API and sync contract; do not make product sync depend on FolderSync/SFTP.
- Keep SFTP only as an early connectivity PoC.
- Each client that is not the owner has a durable offline Outbox and sync cursor. The owner applies its own Mutations at once and keeps them in its Outbox with their results.
- Do not assume Tailscale provides storage, queueing, app authentication, or an always-awake Windows host.
- Implement pairing, per-device tokens, revocation, idempotency, resumable transfer, and conflict handling.
- iPadOS uses native SwiftUI; PencilKit drawing and PDFKit documents must be stored as separate annotation/revision layers, never by mutating the original attachment.
- Preserve iPad annotations in a cross-platform form (structured annotation data and/or derived PDF overlay) so Windows and Android can view them.
- Do not blindly last-write-wins overwrite concurrent edits to notes or annotation layers.
