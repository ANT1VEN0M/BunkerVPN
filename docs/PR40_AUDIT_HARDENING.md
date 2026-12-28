# PR #40 audit hardening follow-up

This branch contains follow-up changes based on the independent read-only audit of the
Last-Good Snapshot implementation.

## Changes

- Startup cleanup of legacy built-in subscriptions is now best-effort. Missing legacy
  records are skipped, and a damaged legacy index is logged instead of crashing
  `Application.onCreate` in every process.
- Snapshot capture releases malformed or stale restore markers. If another valid
  snapshot remains, its slot is protected while the other slot receives the new capture.
- A new restore marker is persisted only after the selected snapshot and every profile
  payload have passed validation.
- Profile deletion paths (`removeServer`, `removeServerViaSubid`, and `removeServers`)
  now serialize through the shared MMKV profile-index lock.
- Subscription record/index writes and raw profile writes now use the same lock.
- Deletion preserves payloads whenever another subscription index still owns the GUID
  or ownership cannot be established safely.

## Validation status

The changes require the Android PR workflow:
` :app:testPlaystoreDebugUnitTest :app:compilePlaystoreDebugKotlin :app:assemblePlaystoreDebug `.

The following high-risk areas remain explicitly open until dedicated tests/review are added:

- Real MMKV multi-process contention and crash injection.
- Android Keystore first-use under parallel process startup.
- Full transactional behavior when cleanup fails after index publication.
- Integration coverage for restore, subscription removal, and global clear.

This follow-up does not merge PR #39 or PR #40 and does not modify `main`.


## Background refresh vs subscription deletion

- Background metadata writes use `updateSubscriptionIfPresent` under the profile-index lock. They update an existing record only and never republish a removed ID into `SUB_IDS`.
- Remote profile replacement checks that its subscription record still exists while holding the same lock before writing payloads or publishing the new profile index.
- Single-profile and server-index writes reject non-default subscription IDs whose subscription record has already been removed. This prevents a delayed auto-policy-group update from recreating a deleted subscription's profile index.
- The periodic updater does not reschedule a task after its subscription record disappears.
- Remaining validation: exercise deletion racing with a real multi-process worker. `SubscriptionIndexTest` now targets the pure JVM codec and does not initialize native MMKV.


- Subscription-order writes now filter IDs against the current subscription store while holding the same lock, so a stale UI ordering snapshot cannot republish a removed ID.
- Legacy startup cleanup treats a valid empty per-subscription server index as already-cleaned state. Corrupt indexes remain visible to the guarded cleanup path, but empty indexes no longer trigger repeated cleanup on every process start.


- Subscription-index parsing/filtering is extracted into a pure JVM-testable codec. The index writer now uses the current MMKV key set and drops stale IDs before publishing order changes.
- Server removal helpers refuse to create or rewrite indexes for non-default subscriptions whose records have already been deleted.


- Snapshot restore explicitly continues to reject the default/manual profile bucket, even when a default subscription metadata record exists.


## PR #41 independent audit follow-up

The dependent follow-up branch `fix/pr41-audit-followup` adds:

- Best-effort handling for Hysteria2, proxy-chain, and legacy server-index migrations so
  orphaned subscription references cannot crash startup processes; real storage write failures
  leave migration flags unset so a later startup can retry.
- Error handling and group refresh when server-order persistence fails.
- Visible handling of stale subscription edits and rollback of in-memory subscription order
  when persistence fails.
- Cancellation of periodic work when a subscription no longer exists.
- Return the generated ID for newly created subscriptions so their periodic updates are scheduled with the correct identifier.


- Snapshot restore now rejects shared profile GUIDs, and fails closed when other-subscription ownership cannot be read, preventing a restore from overwriting payloads referenced by another subscription.

Native MMKV multi-process/crash integration coverage remains open; these changes do not
claim to prove those behaviors. Legacy cleanup now also detects encrypted snapshot blobs
for known legacy subscription IDs, including unreadable blobs, so they can be included in
the guarded cleanup path.


## PR #42 follow-up hardening (separate branch)

Branch: `fix/pr42-audit-hardening`, based on PR #42 head
`aafb3b9c907918296a2222d8c6959f002e8a99aa`.

- Snapshot restore validates every profile before changing snapshot slots, persists the target slot/generation marker first, then captures the current state into the other slot. A separate backup-ready marker makes interrupted capture retryable; cleanup removes readiness before releasing the target pin.
- Legacy server-index migration now uses a per-subscription completion marker under the same MMKV profile-index lock as index publication. Existing non-empty indexes are never overwritten by stale legacy data. The legacy source is removed only after all known entries are handled and the global migration flag is persisted.
- Startup initialization isolates each step with logging so a storage write exception does not escape `Application.onCreate`; failed steps can retry on later initialization.
- Subscription save UI catches storage exceptions. A newly-created subscription record is rolled back if publishing its ID into `SUB_IDS` fails.
- WorkManager scheduling rechecks subscription existence after enqueue and cancels work published during a concurrent deletion.
- Post-backup-restore initialization runs on IO rather than the UI thread.
- `removeAllServer` clears the dedicated snapshot store wholesale and removes stale restore markers and empty server-index keys, including orphaned snapshot IDs.

Still outstanding: instrumentation tests with real MMKV multi-process access, Keystore concurrency, and process termination at each restore/migration commit boundary. CI build success does not replace these tests.


### Additional PR #43 crash-recovery and migration safeguards

- Added a restore-applied marker written only after profile payloads, subscription index, selection and obsolete-payload cleanup have completed. If the process dies while releasing markers, the next call performs marker cleanup only and does not overwrite the reverse snapshot.
- Legacy server-index migration now publishes only when the index key is absent. An existing empty index is treated as an intentional state and is never repopulated from stale legacy data.
- Hysteria2 and proxy-chain migrations now update orphaned profile payloads directly under the profile-index lock; they no longer skip them merely because the former subscription record is gone.
- Legacy migration distinguishes an already-absent profile payload from a present but unreadable payload. The former is skipped; the latter keeps migration pending.
- A failed per-subscription migration result or failed completion-marker write keeps the global migration pending for retry.


- Restore cleanup now writes an `_APPLIED` marker only after the data/index/selection mutation is complete. A retry that finds this marker performs marker cleanup only and never overwrites the pre-restore reverse snapshot.
- Legacy index migration publishes only when the per-subscription index key is absent. An existing empty index is preserved as an intentional user state.
- Subscription deletion keeps the empty index key until cross-subscription group references have been inspected, then removes it; this avoids turning cleanup into an unconditional fail-closed orphan leak.
- Creating the first subscription initializes `SUB_IDS` from existing subscription records when the index key is absent. Corrupt existing `SUB_IDS` fails closed, and newly-created records are rolled back if index publication fails.
- Profile migration now includes orphaned indexes and directly migrates orphaned profile payloads under the shared lock. Missing legacy payloads are skipped; present-but-unreadable payloads keep migration pending.


- Added strict migration-only index enumeration under the shared lock. Corrupt `SUB_IDS`, unreadable `SUB_SERVERS_*`, or unavailable key enumeration now keeps Hysteria2/proxy-chain migration pending instead of silently marking it complete.
- Subscription creation validates an existing `SUB_IDS` before publishing. If the key is absent, it seeds the new index from all existing subscription records and writes it even when the new ID is already in that seed list.
- If first-time subscription storage or index publication fails, the newly created record is rolled back; existing records are not removed.


- Interrupted restore markers are no longer discarded when their exact slot/generation is missing or corrupt. Snapshot capture now fails closed and preserves the marker; a remote subscription replacement is also rejected while recovery is unresolved and the replacement's snapshot cannot be secured. This prevents a refresh from silently overwriting a partially restored state or converting the reverse snapshot into an apparent Last-Good target.


## PR #43 independent audit follow-up

Branch: `fix/pr43-audit-findings`, based on PR #43 head
`190f488af05e6e10591f5f0e13d000b828b89690`.

- `encodeSubscription` now validates the existing `SUB_IDS` index before replacing a stored subscription payload. If a later write fails, the previous JSON payload is restored; a new record is removed on failure.
- All profile replacement paths now reject work while a restore marker exists, including manual imports that bypass the remote shrink guard.
- Restore treats marker-key presence as pending recovery even when the marker value cannot be decoded. Snapshot capture also fails closed on malformed marker values.
- Last-Good preview is hidden while recovery is pending. A confirmed recovery-reset action explicitly deletes both encrypted snapshots before clearing markers; if deletion fails, the markers remain and replacement stays blocked.
- Subscription deletion no longer clears recovery markers after a failed snapshot deletion. A startup cleanup pass retries orphan snapshot deletion using those retained markers.
- `removeAllServer` also removes legacy per-subscription migration markers. Subscription-index rollback failure is surfaced and payload deletion is skipped.
- Initial subscription update scheduling is now best-effort after the subscription record is committed, preventing a scheduling exception from leaving the editor open and allowing duplicate creation.

Still outstanding: device-level MMKV multi-process and Keystore tests, forced process termination at each recovery boundary, and end-to-end UI validation on Android. Build/CI success alone does not establish those guarantees.


### Follow-up: durable snapshot cleanup marker

A dedicated `BUNKER_SNAPSHOT_CLEANUP_<subscriptionId>` marker is now published before the subscription record is removed. This covers the case where a subscription had no pending restore marker but its encrypted snapshot deletion failed or the process died during deletion. Startup cleanup scans both restore markers and cleanup markers, retries deletion for subscriptions whose records are absent, and removes the markers only after the snapshot repository deletion succeeds. `removeAllServer` clears the new cleanup-marker prefix together with the snapshot store.


The cleanup marker is written before the first server-index mutation, not merely before deleting the subscription record. This closes the crash window where the indexes could be changed while no durable cleanup marker existed. If an index write fails and the subscription record remains, startup cleanup sees that record and safely skips the marker; the marker is retained for a later successful deletion or cleanup pass.


### Interrupted subscription deletion recovery

Startup now resumes deletion intents recorded by the dedicated cleanup marker instead of treating a still-present subscription record as a reason to skip cleanup. The marker stores the original server GUID list before the first index mutation, allowing a retry to finish payload cleanup even if the published server index was already emptied before process death. Restore-only markers remain a separate state and are never interpreted as deletion requests. Cleanup retries run outside the marker-enumeration lock and enter the normal locked deletion path, avoiding nested acquisition of the profile-index lock.


### Resumable remove-all operation

`removeAllServer()` now writes a durable `BUNKER_REMOVE_ALL_PENDING` intent before the first index mutation. Startup checks the marker before per-subscription cleanup and retries the same bulk clear. The marker is removed only after the profile, affiliation, raw-config and encrypted snapshot stores are verified empty and subscription indexes/cleanup markers are cleared. If an index write or store clear is interrupted, the marker remains for the next startup attempt. This is intentionally idempotent: the operation clears server profiles, not subscription definitions.


### Guard all profile mutations during interrupted restore

The pending-restore guard now also protects single-profile additions, server removals, bulk profile removals, raw-config updates, and startup profile migrations. These operations previously bypassed the batch replacement guard and could mutate data while a restore transaction was pinned. Migration updates are deferred rather than treated as completed; subscription deletion remains an explicit separate user intent.


Remove-all recovery is fail-closed: if the bulk clear cannot be resumed, startup stops that cleanup pass instead of interpreting per-subscription deletion markers independently. The bulk operation now requires successful key enumeration after clearing and verifies that restore, snapshot-cleanup, legacy-migration and per-subscription server-index keys are gone before removing its durable intent marker.


### Verify snapshot deletion before clearing markers

MMKV `remove()` does not return a success value. Snapshot repository deletion now checks that neither encrypted slot remains readable/present after both removals. If either slot remains or storage cannot be read, deletion throws and the caller retains its durable cleanup/restore markers for a later retry. This closes the gap where a silent storage failure could previously be mistaken for successful cleanup.



### PR #45 independent audit remediation (follow-up)

The read-only audit found that a cleanup marker written before index mutation could be
mistaken for a committed deletion after a failed operation. Startup cleanup now resumes a
subscription deletion only when the cleanup marker exists **and the subscription record is
already absent**. If the record remains, startup preserves it; an explicit retry can continue
the deletion. The subscription record removal is read back and verified. If encrypted snapshot
deletion fails after the subscription has been removed, the durable cleanup marker is retained,
but the caller is allowed to finish updater cancellation and default-subscription repair.

Global remove-all now uses two journal phases:

- `PREPARED` is written before index mutation. A failed operation attempts to restore every
  changed index and verifies the restored values. If rollback succeeds, the marker is removed.
  A remaining `PREPARED` or unreadable marker blocks automatic destructive retry.
- `COMMITTED` is written only after every subscription server index is cleared. Startup may
  resume the destructive clear only for this exact committed state. Preview and restore are
  blocked while any remove-all marker exists.

The global clear verifies the encrypted snapshot store immediately after clearing it and before
removing restore markers, removes the legacy `ANG_CONFIGS` index, and clears even a dangling
selected-server value. Legacy Hysteria2, proxy-chain, and server-list migrations are deferred
while remove-all recovery is unresolved.

Additional restore mutation guards now cover selected-server changes, per-subscription server
index publication, server test-delay metadata, raw profile updates, legacy index migration,
and orphan-profile cleanup. Ownership checks consider both the profile payload's subscription
ID and every indexed subscription that references the GUID; unreadable ownership indexes fail
closed. Restore-only orphan cleanup now verifies that the subscription ID is absent from
`SUB_IDS` and that no non-empty per-subscription index still references it.

`encodeSubscription` now validates against the already-decoded index list rather than
re-reading a potentially corrupt index, and verifies rollback of an existing record or removal
of a newly-created record. A failed rollback is attached as a suppressed exception and logged.

Applied-state recovery discard now deletes both encrypted snapshot slots before clearing its
markers, matching the confirmation text shown to the user.

Pure JVM tests cover the startup decision rules for uncommitted subscription deletion and
the `PREPARED` versus `COMMITTED` remove-all journal. These are policy tests, not MMKV
integration tests. Real MMKV multi-process contention, Keystore concurrency, and process-kill
testing at each transaction boundary remain outstanding; a green build must not be interpreted
as proof of those behaviors.

### Roll back both subscription stores on failed publication

Subscription creation/replacement now captures the exact pre-write `SUB_IDS` value and whether the key existed before changing either store. If index publication fails, it restores or removes the index to match that original state and verifies the read-back. It then restores the previous subscription JSON. A newly-created record is removed only when index rollback is verified; if the index state is uncertain, the record is preserved so a possibly-published ID cannot become dangling. Rollback failures are attached to the original error and logged; the operation never reports success when either side cannot be verified.


### Follow-up audit hardening — remove-all, global import barrier, and orphan recovery

The remove-all journal now persists every original per-subscription index before writing
`PREPARED`. A separate manifest lists the complete expected backup set; startup verifies
that manifest and every backup before attempting rollback. Backups preserve the distinction
between a missing index key and an intentionally empty index. A `PREPARED` transaction
restores and verifies the original indexes before releasing its barrier. If rollback fails,
the journal and backups remain for another retry. A `COMMITTED` transaction resumes payload
cleanup without being downgraded to `PREPARED`. Journal writes and selected-server removal
are read back before the operation is acknowledged.

All `saveServerProfiles()` paths now consult the global recovery barrier, including default
imports and manual append imports. A non-default destination must still exist in subscription
storage, regardless of whether the import is manual or remote. Subscription deletion is
blocked while any restore/remove-all recovery is pending, preventing deletion of the only UI
entry that could expose a restore marker. An already-committed deletion journal with its
subscription row absent is the exception only when no unrelated restore or remove-all
transaction is pending: startup may finish that deletion and remove its remaining
snapshot/restore markers rather than deadlocking behind its own cleanup barrier.

The subscriptions screen now enumerates restore-marker keys independently of subscription
rows. Orphan markers are displayed with an explicit discard action; the discard operation no
longer requires the subscription record to exist. This makes the recovery barrier manageable
when a stale marker outlives its subscription row. Restore commit and reverse-snapshot-ready
signals use marker-key presence because those keys are only written after their respective
phases complete, avoiding a false fallback from typed boolean decoding.

Subscription order writes merge the requested UI order with still-live IDs from the current
index and storage, so a stale screen cannot hide a subscription created by another process.
A corrupt global `SUB_IDS` index no longer prevents independent deletion journals from being
retried. The legacy boolean cleanup-marker fallback is accepted only when the stored value
decodes as boolean true; other unreadable values fail closed. The immediate rollback path for a
failed subscription-index publication also verifies the restored server-index read-back.

These changes still require real-device instrumentation for MMKV MULTI_PROCESS, process-kill
boundaries, Keystore behavior, and cross-process import/restore races. CI unit/build success
does not replace those tests.

One legacy edge remains intentionally unresolved: if a pre-journal boolean cleanup marker is
present, the subscription row still exists, and its server index has already become empty, the
original GUID list cannot be recovered from that marker. Startup refuses to invent the list or
silently commit destructive cleanup; the marker remains for explicit recovery. A safe migration
must determine whether profile payload ownership can be reconstructed without claiming unknown
or corrupt payloads. This case is included in the requested independent follow-up review.


### Follow-up findings from the independent PR #45 audit

All profile mutation paths now use a strict existing-index decoder before writing payloads or
publishing/removing indexes. A missing index is treated as a new empty bucket; a present but
blank, malformed, wrong-typed, duplicate, or otherwise invalid index rejects the mutation.
The permissive `decodeServerList()` remains only for display/compatibility reads. The strict
path is applied to single-profile insertion, manual and remote batch imports (append and
replace), the public server-index writer used by list/reorder flows, and
single/bulk/subscription-wide removals. The orphan cleaner already aborts its
classification if any existing index is unreadable, preserving payloads. A malformed
`SUB_SERVERS_` key with an empty subscription suffix is also treated as unknown ownership:
profile deletion and ownership-sensitive metadata updates fail closed, and strict migration
enumeration refuses to skip that index. The shared index publisher also rejects proposed lists
containing blank or duplicate GUIDs, including lists supplied by reorder/import callers.

Subscription metadata creation and update now also respect the global recovery barrier.
Recovery-marker removal is verified by reading key presence back; the primary restore or
cleanup marker is removed last. Startup rollback accepts the legacy boolean cleanup marker only when it decodes to true.
If its index is already empty, it scans readable profile payloads under the profile-index lock
and reconstructs only GUIDs whose `subscriptionId` exactly matches the target subscription.
Any unreadable payload makes ownership uncertain, so recovery aborts and preserves the marker
and payloads rather than guessing.

The subscriptions screen exposes the remove-all journal state and a guarded retry action.
The retry API requires a marker to still exist, so it cannot accidentally start a new remove-all.
A valid `PREPARED` journal rolls back and a valid `COMMITTED` journal resumes the user's
previously committed clear. Unknown or unreadable journals remain fail-closed during automatic
recovery. For a damaged journal that cannot be repaired, the UI exposes a separate,
confirmation-gated emergency action only when the marker is unknown/unreadable or a normal
recovery retry has failed. That action **finishes deleting all server profiles**, raw configs,
affiliation/ping data, and encrypted snapshots, then removes the barrier only after read-back
verification. Subscription records and their URLs are retained. This is intentionally
destructive and is not presented as a data-preserving repair; it exists so a corrupted journal
cannot permanently lock the app after the user explicitly confirms the full profile wipe.

After a committed remove-all, cleanup enumerates and verifies every remaining
`SUB_SERVERS_*` key directly, including malformed keys with an empty suffix, so such a key
cannot keep the committed transaction in an endless retry loop.

Unit tests now exercise strict index decoding for absent, intentionally empty, malformed,
wrong-typed, duplicate, blank-entry, and valid indexes. They do not simulate actual MMKV
corruption or multi-process behavior. The two high-severity scenarios still require Android
instrumentation and a reviewed recovery design for damaged remove-all journals.


### Follow-up: damaged remove-all journal escape hatch

The independent audit identified a permanent lockout if a remove-all marker or its backups
become unreadable. Automatic recovery still refuses to guess whether an unknown marker means
`PREPARED` or `COMMITTED`. The subscriptions screen now exposes an explicit emergency
completion action behind a destructive confirmation. It idempotently clears all server profile
payload stores, affiliation/raw metadata, encrypted snapshots, every per-subscription server
index, restore/cleanup/migration markers, and remove-all backup metadata. It retains subscription
definitions and URLs. The global barrier is removed last and only after every relevant store and
key has been read back as empty/absent. If the process dies or any read-back fails, the marker
remains and the action can be retried. This is a deliberate full-profile deletion, not a
payload-preserving recovery.


### Follow-up: subscription cleanup and orphan safety

Orphan-profile cleanup now refuses to run while **any** per-subscription cleanup journal exists,
because an empty index may be an intermediate deletion phase rather than proof that its payloads
are orphaned. It also fails closed if key enumeration is unavailable or a malformed
`SUB_SERVERS_` key has an empty subscription suffix. Ownership-sensitive cross-group reads
apply the same malformed-key guard.


### Follow-up remediation — emergency remove-all and orphan cleanup barriers

The emergency recovery action now changes the durable remove-all journal to `COMMITTED` and verifies the value before clearing any profile payload store. If the process stops after that point, startup resumes the destructive operation instead of treating the journal as `PREPARED` and restoring indexes that reference deleted payloads. The emergency action remains explicitly destructive and requires a separate acknowledgement in the UI; the dialog tells the user to retry normal recovery first.

Orphan-profile cleanup now refuses to classify or delete payloads while any subscription cleanup journal exists. It also fails closed when a malformed `SUB_SERVERS_` key has an empty subscription suffix, or when profile payload key enumeration is unavailable. The same malformed-index check is used by cross-subscription ownership lookup. These guards prevent a pending subscription deletion from losing the payloads needed by its rollback journal.

Legacy boolean cleanup recovery now attempts to reconstruct the original GUID set only from readable profile payloads whose embedded subscription ID exactly matches the subscription being recovered. If any payload cannot be decoded, recovery aborts and preserves the marker and payloads rather than guessing ownership. This is a conservative fallback; it still needs real MMKV upgrade/process-kill tests.

The public server-index persistence helper rejects blank and duplicate GUIDs. The public reorder/update path performs strict decoding of the currently stored index before publishing a new list, so a present but malformed index is not treated as an empty bucket.

Pure JVM tests cover malformed empty-suffix keys, cleanup-marker detection, and invalid index values. These tests do not establish native MMKV behavior. Android instrumentation remains required for multi-process visibility, actual corruption/CRC recovery, process termination during emergency wipe and subscription deletion, and Keystore access.


### Validation gate after the latest remediation

The source-level fixes above are present on the PR head, but this PR remains **Draft / NOT READY** until CI completes on the exact current head and the Android instrumentation matrix is run. In particular, pure JVM tests cannot prove MMKV multi-process locking, crash consistency, or Android Keystore behavior. Do not treat the emergency recovery path as a substitute for preserving a device backup before testing.


## Follow-up after independent audit of PR #45 (2026-12-28)

The independent read-only audit identified a test compilation failure and additional recovery/concurrency gaps. The following follow-up changes were applied on the PR #45 head branch:

- Fixed malformed Kotlin JSON test literals by using raw strings and added wrong-typed JSON cases (number, boolean, null).
- Changed strict index decoding to parse a JSON array and require every entry to be a JSON string; Gson's scalar-to-string coercion is no longer accepted.
- Startup remove-all recovery now calls `removeAllServer(recoveryOnly = true)` after observing a pending marker. If another process already completed recovery and removed the marker, a stale observer cannot start a fresh destructive remove-all.
- Profile mutations for a subscription now fail closed while that subscription's cleanup journal is pending. The subscription-deletion retry path explicitly permits its own cleanup journal while continuing to respect global remove-all/restore barriers.
- Legacy cleanup reconstruction skips undecodable profile payloads instead of treating them as deletion candidates. Such payloads are not added to the recovered deletion list and remain protected by the orphan cleaner's undecodable-payload handling.
- Public server-index reorder writes now require exact membership equality with the current index, then read the written index back. A stale UI order cannot silently drop or resurrect profile GUIDs.
- Profile replacement now reads the published index back and verifies it before deleting replaced payloads.

Remaining audit items are not claimed as resolved by these changes:

- Backup/restore still needs a process-safe transaction design; a simple preflight marker check is insufficient to close the race with other app processes.
- Pending subscription-deletion journals are now surfaced in the subscription UI and can be retried there. A malformed cleanup marker with an empty subscription suffix is surfaced as an explicit warning, but cannot be repaired automatically; it remains fail-closed and requires a deliberate recovery procedure.
- The full Android instrumentation matrix (MMKV multi-process locking, process-kill boundaries, Keystore concurrency, and backup/restore races) remains required. JVM tests and APK compilation do not prove these platform behaviours.
- CI must pass on the final exact PR head, not merely on an earlier source commit.


### Follow-up from independent audit of HEAD 8e4b5dab

- Cleanup journal IDs and malformed-marker state are now read together under one profile-index lock, preventing a mixed UI snapshot.
- An unreadable cleanup-journal enumeration is represented as an explicit error state, not as a fake subscription ID.
- Cleanup Retry now rejects duplicate launches and rethrows coroutine cancellation instead of reporting cancellation as an ordinary cleanup failure. The UI disables the action while loading.
- Subscription order publication now reads back and strictly decodes `SUB_IDS`; a successful MMKV encode return without the expected persisted value is treated as failure.

Still unresolved: Backup/Restore uses whole-MMKV backup/restore APIs outside a process-wide quiescence protocol. A marker check or the current profile-index lock alone cannot make file replacement safe while other app processes or writers remain active. This remains a HIGH finding. Do not treat this PR as merge-ready until a defensible cross-process quiescence/rollback design and Android instrumentation tests exist. The proposed process-list check alone is not sufficient proof that all writers have stopped.

Validation note: the follow-up changes above require a fresh exact-HEAD CI run; cancelled runs for intermediate commits are not validation evidence.


### Follow-up from independent audit of HEAD 12b35768

- Added an explicitly confirmed recovery action for the malformed empty-ID subscription cleanup journal. It removes only the exact `BUNKER_SNAPSHOT_CLEANUP_` key under the profile-index lock and verifies that key is absent.
- The action does not delete profile payloads, subscription records, indexes, or snapshots. The confirmation warns that any original GUID list held only by the malformed journal is irrecoverable after discarding it, and leftover profiles may need manual review.
- This targeted action does not resolve the Backup/Restore HIGH finding. Whole-MMKV backup/restore remains unsafe until cross-process writer quiescence, durable safety backup/rollback, and Android instrumentation prove crash consistency.

## Follow-up from independent audit of HEAD e5e8efc

The malformed cleanup-journal escape hatch now catches storage-removal failures in the ViewModel, preserves coroutine cancellation, logs the underlying exception, reports failure to the user, and reloads the recovery state in a `finally` block.

The discard operation now enumerates the exact keys under the profile-index lock and removes only keys whose suffix after `BUNKER_SNAPSHOT_CLEANUP_` is blank (including whitespace-only suffixes). Each exact key is removed with read-back verification. Journals with non-blank subscription IDs are untouched. EN/RU guidance now describes the whitespace-only case and the data that remains preserved.

Still unresolved:
- HIGH: Backup/Restore has no cross-process write quiescence, durable restore journal, complete verification, or rollback after partial native MMKV restore.
- LOW: legacy recovery still omits unreadable payloads from its reconstructed GUID list without surfacing a skipped count. The undecodable payloads remain protected from deletion, but can become undiscoverable through the recovered subscription index.
- Android instrumentation remains absent; CI compile success does not validate MMKV multi-process contention or process-kill recovery.

Do not merge until the Backup/Restore protocol and platform-level recovery tests are addressed.
