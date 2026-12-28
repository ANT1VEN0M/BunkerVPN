package com.v2ray.ang.handler

import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ProfileReplacementTest {

    @Test
    fun `prefers a full match over a remarks-only match`() {
        val profiles = linkedMapOf(
            "remarks" to profile(remarks = "selected", server = "other"),
            "full" to profile(remarks = "selected", server = "host", port = "443", password = "secret"),
        )

        val result = ProfileReplacement.findSelectedReplacement(
            profiles = profiles,
            currentSelection = "old",
            selectedProfile = profile(
                remarks = " selected ",
                server = "HOST",
                port = "443",
                password = "secret",
            ),
        )

        assertEquals("full", result)
    }

    @Test
    fun `uses a remarks match when no full match exists`() {
        val profiles = linkedMapOf(
            "other" to profile(remarks = "other", server = "host"),
            "remarks" to profile(remarks = "selected", server = "other"),
        )

        val result = ProfileReplacement.findSelectedReplacement(
            profiles = profiles,
            currentSelection = "old",
            selectedProfile = profile(remarks = "selected", server = "host"),
        )

        assertEquals("remarks", result)
    }

    @Test
    fun `matches endpoint and password when remarks are unavailable`() {
        val profiles = linkedMapOf(
            "endpoint" to profile(server = "host", port = "443", password = "secret"),
            "other" to profile(server = "other", port = "443", password = "secret"),
        )

        val result = ProfileReplacement.findSelectedReplacement(
            profiles = profiles,
            currentSelection = "old",
            selectedProfile = profile(server = "HOST", port = "443", password = "secret"),
        )

        assertEquals("endpoint", result)
    }

    @Test
    fun `falls back to the first replacement profile`() {
        val profiles = linkedMapOf(
            "first" to profile(server = "first"),
            "second" to profile(server = "second"),
        )

        val result = ProfileReplacement.findSelectedReplacement(
            profiles = profiles,
            currentSelection = "old",
            selectedProfile = profile(server = "unmatched"),
        )

        assertEquals("first", result)
    }

    @Test
    fun `selects the first profile when there is no current selection`() {
        val result = ProfileReplacement.findSelectedReplacement(
            profiles = linkedMapOf(
                "first" to profile(server = "first"),
                "second" to profile(server = "second"),
            ),
            currentSelection = null,
            selectedProfile = null,
        )

        assertEquals("first", result)
    }

    @Test
    fun `keeps an existing selection when it is outside the replaced group`() {
        val result = ProfileReplacement.findSelectedReplacement(
            profiles = mapOf("candidate" to profile(server = "host")),
            currentSelection = "other-group",
            selectedProfile = null,
        )

        assertNull(result)
    }

    @Test
    fun `interrupted restore aborts when its exact pinned snapshot is unavailable`() {
        assertEquals(true, ProfileReplacement.shouldAbortRestoreWhenPinnedSnapshotMissing(true, false))
        assertEquals(false, ProfileReplacement.shouldAbortRestoreWhenPinnedSnapshotMissing(true, true))
        assertEquals(false, ProfileReplacement.shouldAbortRestoreWhenPinnedSnapshotMissing(false, false))
    }

    @Test
    fun `corrupt restore marker remains pending when its key exists`() {
        assertEquals(true, ProfileReplacement.hasPendingRestore(true))
        assertEquals(false, ProfileReplacement.hasPendingRestore(false))
    }

    @Test
    fun `rejects present recovery flags that do not decode to true`() {
        assertEquals(true, ProfileReplacement.isCorruptJournalFlag(true, false))
        assertEquals(false, ProfileReplacement.isCorruptJournalFlag(true, true))
        assertEquals(false, ProfileReplacement.isCorruptJournalFlag(false, false))
    }

    @Test
    fun `server index writes reject blank and duplicate GUIDs`() {
        assertEquals(true, ProfileReplacement.isValidServerIndex(emptyList()))
        assertEquals(true, ProfileReplacement.isValidServerIndex(listOf("one", "two")))
        assertEquals(false, ProfileReplacement.isValidServerIndex(listOf("one", "")))
        assertEquals(false, ProfileReplacement.isValidServerIndex(listOf("one", "one")))
    }

    @Test
    fun `pending cleanup markers block orphan classification`() {
        assertEquals(
            true,
            ProfileReplacement.hasPendingSubscriptionCleanup(
                listOf("BUNKER_SNAPSHOT_CLEANUP_sub1"),
                "BUNKER_SNAPSHOT_CLEANUP_",
            ),
        )
        assertEquals(
            false,
            ProfileReplacement.hasPendingSubscriptionCleanup(
                listOf("BUNKER_SNAPSHOT_RESTORE_sub1"),
                "BUNKER_SNAPSHOT_CLEANUP_",
            ),
        )
    }

    @Test
    fun `detects malformed server index keys with an empty subscription id`() {
        assertEquals(false, ProfileReplacement.hasEmptyServerIndexId(listOf("SUB_SERVERS_sub1"), "SUB_SERVERS_"))
        assertEquals(true, ProfileReplacement.hasEmptyServerIndexId(listOf("SUB_SERVERS_", "SUB_SERVERS_sub1"), "SUB_SERVERS_"))
        assertEquals(false, ProfileReplacement.hasEmptyServerIndexId(listOf("OTHER_"), "SUB_SERVERS_"))
    }

    @Test
    fun `profile reorder must preserve index membership`() {
        assertEquals(true, ProfileReplacement.hasSameServerIndexMembers(listOf("a", "b"), listOf("b", "a")))
        assertEquals(false, ProfileReplacement.hasSameServerIndexMembers(listOf("a", "b"), listOf("a")))
        assertEquals(false, ProfileReplacement.hasSameServerIndexMembers(listOf("a"), listOf("a", "c")))
        assertEquals(false, ProfileReplacement.hasSameServerIndexMembers(listOf("a"), listOf("a", "a")))
    }

    @Test
    fun `strict index decoding distinguishes missing empty and corrupt indexes`() {
        assertEquals(emptyList<String>(), ProfileReplacement.decodeExistingServerIndex(false, null))
        assertEquals(emptyList<String>(), ProfileReplacement.decodeExistingServerIndex(true, "[]"))
        assertNull(ProfileReplacement.decodeExistingServerIndex(true, null))
        assertNull(ProfileReplacement.decodeExistingServerIndex(true, ""))
        assertNull(ProfileReplacement.decodeExistingServerIndex(true, "{broken"))
        assertNull(ProfileReplacement.decodeExistingServerIndex(true, "[1,2]"))
        assertNull(ProfileReplacement.decodeExistingServerIndex(true, "[true]"))
        assertNull(ProfileReplacement.decodeExistingServerIndex(true, "[null]"))
        assertNull(ProfileReplacement.decodeExistingServerIndex(true, """["one","one"]"""))
        assertNull(ProfileReplacement.decodeExistingServerIndex(true, """["one",""]"""))
        assertEquals(listOf("one", "two"), ProfileReplacement.decodeExistingServerIndex(true, """["one","two"]"""))
    }

    @Test
    fun `publishes a subscription index when the id was not previously listed`() {
        assertEquals(true, ProfileReplacement.shouldPublishSubscriptionIndex(false, true))
        assertEquals(true, ProfileReplacement.shouldPublishSubscriptionIndex(true, false))
        assertEquals(false, ProfileReplacement.shouldPublishSubscriptionIndex(true, true))
    }

    @Test
    fun `does not resume a failed subscription deletion while its record remains`() {
        assertEquals(false, ProfileReplacement.shouldResumeSubscriptionDeletion(true, true))
        assertEquals(true, ProfileReplacement.shouldResumeSubscriptionDeletion(true, false))
        assertEquals(false, ProfileReplacement.shouldResumeSubscriptionDeletion(false, false))
    }

    @Test
    fun `only resumes a committed remove-all journal automatically`() {
        assertEquals(true, ProfileReplacement.shouldResumeRemoveAll(true, "COMMITTED"))
        assertEquals(false, ProfileReplacement.shouldResumeRemoveAll(true, "PREPARED"))
        assertEquals(false, ProfileReplacement.shouldResumeRemoveAll(true, null))
        assertEquals(false, ProfileReplacement.shouldResumeRemoveAll(false, "COMMITTED"))
    }

    @Test
    fun `blocks every profile replacement while restore is pending`() {
        assertEquals(true, ProfileReplacement.shouldBlockProfileReplacement(true))
        assertEquals(false, ProfileReplacement.shouldBlockProfileReplacement(false))
    }

    @Test
    fun `snapshot failure blocks replacement only while recovery is pending`() {
        assertEquals(true, ProfileReplacement.shouldAbortReplacementAfterSnapshotFailure(true))
        assertEquals(false, ProfileReplacement.shouldAbortReplacementAfterSnapshotFailure(false))
    }

    @Test
    fun `snapshot restore rejects shared profile payloads`() {
        assertEquals(
            true,
            ProfileReplacement.hasSharedOrUnknownSnapshotProfiles(
                snapshotServers = listOf("shared", "private"),
                serversInOtherSubscriptions = setOf("shared"),
            ),
        )
    }

    @Test
    fun `snapshot restore rejects profile ownership when other indexes are unreadable`() {
        assertEquals(
            true,
            ProfileReplacement.hasSharedOrUnknownSnapshotProfiles(
                snapshotServers = listOf("profile"),
                serversInOtherSubscriptions = null,
            ),
        )
    }

    @Test
    fun `snapshot restore allows profiles owned only by the restored subscription`() {
        assertEquals(
            false,
            ProfileReplacement.hasSharedOrUnknownSnapshotProfiles(
                snapshotServers = listOf("one", "two"),
                serversInOtherSubscriptions = emptySet(),
            ),
        )
    }

    @Test
    fun `snapshot restore does not override a selection from another subscription`() {
        assertEquals(
            false,
            ProfileReplacement.shouldApplySnapshotSelection(
                currentSelection = "server-from-other-subscription",
                serversInOtherSubscriptions = setOf("server-from-other-subscription"),
            ),
        )
    }

    @Test
    fun `snapshot restore may replace a selection belonging to the restored subscription`() {
        assertEquals(
            true,
            ProfileReplacement.shouldApplySnapshotSelection(
                currentSelection = "old-server",
                serversInOtherSubscriptions = emptySet(),
            ),
        )
    }

    @Test
    fun `snapshot restore leaves selection unchanged when other subscription ownership is unknown`() {
        assertEquals(
            false,
            ProfileReplacement.shouldApplySnapshotSelection(
                currentSelection = "possibly-foreign-server",
                serversInOtherSubscriptions = null,
            ),
        )
    }

    @Test
    fun `snapshot restore may restore selection when none is currently selected`() {
        assertEquals(
            true,
            ProfileReplacement.shouldApplySnapshotSelection(
                currentSelection = null,
                serversInOtherSubscriptions = emptySet(),
            ),
        )
    }

    @Test
    fun `removes only unreferenced superseded payloads`() {
        val result = ProfileReplacement.findRemovablePayloads(
            replacedServers = listOf("orphan", "selected", "replacement", "cross-group"),
            replacementServers = setOf("replacement"),
            protectedServer = "selected",
            serversReferencedByOtherGroups = setOf("cross-group"),
        )

        assertEquals(setOf("orphan"), result)
    }

    @Test
    fun `keeps payloads shared by another subscription`() {
        val result = ProfileReplacement.findRemovablePayloads(
            replacedServers = listOf("shared", "private"),
            replacementServers = emptySet(),
            protectedServer = null,
            serversReferencedByOtherGroups = emptySet(),
            protectedServers = setOf("shared"),
        )

        assertEquals(setOf("private"), result)
    }

    @Test
    fun `keeps all payloads when another group index is unreadable`() {
        val result = ProfileReplacement.findRemovablePayloads(
            replacedServers = listOf("candidate"),
            replacementServers = emptySet(),
            protectedServer = null,
            serversReferencedByOtherGroups = null,
        )

        assertEquals(emptySet<String>(), result)
    }

    @Test
    fun `repeated subscription updates keep one copy of an imported group`() {
        val stored = mutableMapOf<String, ProfileItem>()
        var index = listOf<String>()

        repeat(3) { update ->
            val batch = linkedMapOf(
                "node-$update" to profile(remarks = "node", server = "host"),
                "group-$update" to group(EConfigType.POLICYGROUP, "Auto"),
            )
            val kept = ProfileReplacement.findKeptGroups(
                replacedProfiles = index.associateWith(stored::get),
                profiles = batch.values,
            )
            stored.putAll(batch)
            index = batch.keys.reversed() + kept
        }

        assertEquals(listOf("group-2", "node-2"), index)
    }

    @Test
    fun `keeps hand-made groups and drops groups imported again`() {
        val replaced = linkedMapOf(
            "imported" to group(EConfigType.POLICYGROUP, "Auto"),
            "earlier-copy" to group(EConfigType.POLICYGROUP, "Auto"),
            "hand-made" to group(EConfigType.POLICYGROUP, "Mine"),
            "hand-made-chain" to group(EConfigType.PROXYCHAIN, "Auto"),
            "node" to profile(remarks = "node"),
            "unreadable" to null,
        )

        val result = ProfileReplacement.findKeptGroups(
            replacedProfiles = replaced,
            profiles = listOf(profile(remarks = "node"), group(EConfigType.POLICYGROUP, "Auto")),
        )

        assertEquals(listOf("hand-made", "hand-made-chain"), result)
    }

    @Test
    fun `rejects a suspicious drop from one hundred profiles to five`() {
        assertEquals(
            true,
            ProfileReplacement.shouldRejectSubscriptionShrink(
                oldCount = 100,
                newCount = 5,
                protectSubscriptionShrink = true,
            ),
        )
    }

    @Test
    fun `allows a replacement at the thirty five percent threshold`() {
        assertEquals(
            false,
            ProfileReplacement.shouldRejectSubscriptionShrink(
                oldCount = 100,
                newCount = 35,
                protectSubscriptionShrink = true,
            ),
        )
    }

    @Test
    fun `does not apply shrink protection to manual imports`() {
        assertEquals(
            false,
            ProfileReplacement.shouldRejectSubscriptionShrink(
                oldCount = 100,
                newCount = 5,
                protectSubscriptionShrink = false,
            ),
        )
    }

    @Test
    fun `does not block small subscriptions`() {
        assertEquals(
            false,
            ProfileReplacement.shouldRejectSubscriptionShrink(
                oldCount = 9,
                newCount = 1,
                protectSubscriptionShrink = true,
            ),
        )
    }

    @Test
    fun `rejects replacement when an existing profile cannot be decoded`() {
        assertEquals(
            true,
            ProfileReplacement.shouldRejectSubscriptionShrink(
                oldCount = 0,
                newCount = 20,
                protectSubscriptionShrink = true,
                hasUnreadableOldProfiles = true,
            ),
        )
    }

    @Test
    fun `allows a successfully parsed single custom config to replace a large feed`() {
        assertEquals(
            false,
            ProfileReplacement.shouldRejectSubscriptionShrink(
                oldCount = 100,
                newCount = 1,
                protectSubscriptionShrink = true,
                isSingleCustomConfig = true,
            ),
        )
    }

    @Test
    fun `rejects a group-only replacement after a large subscription`() {
        assertEquals(
            true,
            ProfileReplacement.shouldRejectSubscriptionShrink(
                oldCount = 100,
                newCount = 0,
                protectSubscriptionShrink = true,
            ),
        )
    }

    @Test
    fun `legacy migration publishes only when the index key is absent`() {
        assertEquals(true, ProfileReplacement.shouldPublishLegacyServerIndex(false, emptyList(), false))
        assertEquals(false, ProfileReplacement.shouldPublishLegacyServerIndex(true, emptyList(), false))
        assertEquals(false, ProfileReplacement.shouldPublishLegacyServerIndex(true, listOf("user-edited"), false))
        assertEquals(false, ProfileReplacement.shouldPublishLegacyServerIndex(false, emptyList(), true))
        assertEquals(false, ProfileReplacement.shouldPublishLegacyServerIndex(true, null, false))
    }

    @Test
    fun `treats a missing server index as a new subscription`() {
        assertEquals(emptyList<String>(), ProfileReplacement.decodeExistingServerIndex(false, null))
    }

    @Test
    fun `preserves a valid empty server index`() {
        assertEquals(emptyList<String>(), ProfileReplacement.decodeExistingServerIndex(true, "[]"))
    }

    @Test
    fun `rejects a corrupt existing server index instead of treating it as empty`() {
        assertEquals(null, ProfileReplacement.decodeExistingServerIndex(true, "{broken"))
    }

    @Test
    fun `rejects duplicate or blank GUIDs in an existing server index`() {
        assertEquals(null, ProfileReplacement.decodeExistingServerIndex(true, """["a","a"]"""))
        assertEquals(null, ProfileReplacement.decodeExistingServerIndex(true, """["a"," "]"""))
    }

    private fun group(type: EConfigType, remarks: String) = ProfileItem.create(type).apply {
        this.remarks = remarks
    }

    private fun profile(
        remarks: String = "",
        server: String = "",
        port: String = "",
        password: String = "",
    ) = ProfileItem.create(EConfigType.VMESS).apply {
        this.remarks = remarks
        this.server = server
        this.serverPort = port
        this.password = password
    }
}
