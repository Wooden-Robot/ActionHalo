package com.actionhalo.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramCopyPolicyTest {
    @Test fun wechatNeedsAFreshWriteAtTheUsersCopyTap() {
        val tap = 50_000L
        assertFalse(TelegramCopyPolicy.isWechatCopyAtTap(tap - 1, tap, tap + 120))
        assertTrue(TelegramCopyPolicy.isWechatCopyAtTap(tap, tap, tap + 120))
        assertTrue(TelegramCopyPolicy.isWechatCopyAtTap(tap + 100, tap, tap + 120))
        assertFalse(TelegramCopyPolicy.isWechatCopyAtTap(tap - 201, tap, tap + 120))
        assertFalse(TelegramCopyPolicy.isWechatCopyAtTap(tap + 251, tap, tap + 300))
        assertFalse(TelegramCopyPolicy.isWechatCopyAtTap(tap + 121, tap, tap + 120))
        assertFalse(TelegramCopyPolicy.isWechatCopyAtTap(tap, tap, tap + 1_001))
        assertFalse(TelegramCopyPolicy.isWechatCopyAtTap(tap, tap, tap - 1))
        assertFalse(TelegramCopyPolicy.isWechatCopyAtTap(0, 0, 0))
    }

    @Test fun acceptsOnlyCopyCommandsFromOfficialTelegramButtonClasses() {
        assertTrue(matches("org.telegram.messenger", "Copy"))
        assertTrue(matches("org.telegram.messenger.web", "复制"))
        assertTrue(matches("org.telegram.messenger", "複製"))
        assertFalse(matches("com.example.other", "Copy"))
        assertFalse(matches("org.telegram.messenger.fake", "Copy"))
        assertFalse(matches("org.telegram.messenger", "Copy link"))
        assertFalse(matches("org.telegram.messenger", "Translate"))
        assertFalse(matches("org.telegram.messenger", ""))
        assertFalse(TelegramCopyPolicy.isCopyClick("org.telegram.messenger",
            "org.telegram.ui.Cells.ChatMessageCell", listOf("Copy"), "Copy"))
        assertFalse(TelegramCopyPolicy.isCopyClick("org.telegram.messenger",
            "android.widget.LinearLayout", listOf("Copy", "A message"), "Copy"))
    }

    @Test fun supportsTheSystemCopyLabelWithoutGuessingUnknownTranslations() {
        assertTrue(TelegramCopyPolicy.isCopyClick("org.telegram.messenger",
            "android.widget.LinearLayout", listOf("Kopieren"), "Kopieren"))
        assertFalse(TelegramCopyPolicy.isCopyClick("org.telegram.messenger",
            "android.widget.LinearLayout", listOf("Kopieren"), "Copy"))
    }

    @Test fun menuDiscoveryUsesExactLabelsAndOfficialPackages() {
        assertTrue(TelegramCopyPolicy.supportsPackage("org.telegram.messenger"))
        assertTrue(TelegramCopyPolicy.supportsPackage("org.telegram.messenger.web"))
        assertFalse(TelegramCopyPolicy.supportsPackage(null))
        assertFalse(TelegramCopyPolicy.supportsPackage("org.telegram.messenger.fake"))
        assertTrue(TelegramCopyPolicy.isCopyLabel(" Copy ", "Copy"))
        assertTrue(TelegramCopyPolicy.isCopyLabel("复制", "Copy"))
        assertTrue(TelegramCopyPolicy.isCopyLabel("Kopieren", "Kopieren"))
        assertFalse(TelegramCopyPolicy.isCopyLabel("Copy link", "Copy"))
        assertFalse(TelegramCopyPolicy.isCopyLabel("This message says Copy", "Copy"))
        assertFalse(TelegramCopyPolicy.isCopyLabel("", ""))
    }

    @Test fun customCopyRequiresAnExactKnownOrSystemLabelOnAnAppAction() {
        val copy = 0x7f080123
        val actions = listOf(16 to null, 0x7f080124 to "复制链接", copy to " 复制 ")
        assertEquals(copy, TelegramCopyPolicy.customCopyActionId(actions, "Copy"))
        assertEquals(copy, TelegramCopyPolicy.customCopyActionId(listOf(copy to "Kopieren"), "Kopieren"))
        assertNull(TelegramCopyPolicy.customCopyActionId(emptyList(), "Copy"))
        for (label in listOf(null, "", " ", "复制链接", "Copy link", "Kopieren", "请复制")) {
            assertNull(TelegramCopyPolicy.customCopyActionId(listOf(copy to label), "Copy"))
        }
    }

    @Test fun customCopyNeverInvokesRelabeledSystemActionsOrInvalidResourceIds() {
        // ACTION_CLICK, ACTION_LONG_CLICK and ACTION_COPY are framework actions.
        for (id in listOf(16, 32, 0x4000, 0x01020001, 0, -1, 0x7f000001)) {
            assertNull(TelegramCopyPolicy.customCopyActionId(listOf(id to "复制"), "Copy"))
        }
    }

    @Test fun customCopyRejectsCompetingLabelsAndReusedActionIds() {
        val copy = 0x7f080123
        for (other in listOf(0x7f080124 to "Copy", 16 to "复制", copy to "复制", copy to "删除", copy to null)) {
            assertNull(TelegramCopyPolicy.customCopyActionId(listOf(copy to "复制", other), "Copy"))
        }
    }

    @Test fun delayedOrFutureEventsDoNotReadTheClipboard() {
        assertTrue(TelegramCopyPolicy.isRecentEvent(10_000, 10_100))
        assertFalse(TelegramCopyPolicy.isRecentEvent(0, 100))
        assertFalse(TelegramCopyPolicy.isRecentEvent(10_000, 14_001))
        assertFalse(TelegramCopyPolicy.isRecentEvent(10_001, 10_000))
    }

    @Test fun failedCopyDoesNotReuseOldClipboardContent() {
        assertTrue(TelegramCopyPolicy.isFreshClip(9_990, 10_000, 9_000))
        assertTrue(TelegramCopyPolicy.isFreshClip(10_010, 10_000, 9_000))
        assertFalse(TelegramCopyPolicy.isFreshClip(0, 10_000, 9_000))
        assertFalse(TelegramCopyPolicy.isFreshClip(5_000, 10_000, 9_000))
        assertFalse(TelegramCopyPolicy.isFreshClip(11_000, 10_000, 9_000))
        assertFalse(TelegramCopyPolicy.isFreshClip(10_000, 0, 9_000))
        // A copy from a moment ago is still stale if it preceded this menu opening.
        assertFalse(TelegramCopyPolicy.isFreshClip(9_900, 10_000, 9_950))
        assertFalse(TelegramCopyPolicy.isFreshClip(9_950, 10_000, 9_950))
        assertFalse(TelegramCopyPolicy.isFreshClip(9_990, 10_000, 0))
    }

    @Test fun assistedCopyAcceptsOnlyTheInclusiveActionInterval() {
        assertTrue(TelegramCopyPolicy.isFreshAssistedClip(10_000, 10_000, 10_000))
        assertTrue(TelegramCopyPolicy.isFreshAssistedClip(10_000, 10_000, 10_010))
        assertTrue(TelegramCopyPolicy.isFreshAssistedClip(10_005, 10_000, 10_010))
        assertTrue(TelegramCopyPolicy.isFreshAssistedClip(10_010, 10_000, 10_010))
        // Even a clip just one millisecond before the user's action is stale.
        assertFalse(TelegramCopyPolicy.isFreshAssistedClip(9_999, 10_000, 10_010))
        assertFalse(TelegramCopyPolicy.isFreshAssistedClip(10_011, 10_000, 10_010))
    }

    @Test fun assistedCopyRejectsInvalidOrOverlongActionIntervals() {
        assertFalse(TelegramCopyPolicy.isFreshAssistedClip(0, 0, 10))
        assertFalse(TelegramCopyPolicy.isFreshAssistedClip(10, -1, 10))
        assertFalse(TelegramCopyPolicy.isFreshAssistedClip(10_000, 10_000, 9_999))
        assertTrue(TelegramCopyPolicy.isFreshAssistedClip(14_000, 10_000, 14_000))
        assertFalse(TelegramCopyPolicy.isFreshAssistedClip(10_001, 10_000, 14_001))
        assertFalse(TelegramCopyPolicy.isFreshAssistedClip(Long.MAX_VALUE, 1, Long.MAX_VALUE))
    }

    @Test fun delayedCopyPreviewIsLimitedToTheSecondAfterAValidCopy() {
        assertFalse(TelegramCopyPolicy.isDelayedCopyCandidate(999, 1000, 1010))
        assertFalse(TelegramCopyPolicy.isDelayedCopyCandidate(1010, 1000, 1010))
        assertTrue(TelegramCopyPolicy.isDelayedCopyCandidate(1011, 1000, 1010))
        assertTrue(TelegramCopyPolicy.isDelayedCopyCandidate(2010, 1000, 1010))
        assertFalse(TelegramCopyPolicy.isDelayedCopyCandidate(2011, 1000, 1010))
        assertFalse(TelegramCopyPolicy.isDelayedCopyCandidate(6001, 1000, 6000))
    }

    @Test fun delayedCopyMustMatchTheIndependentlyKnownNativeSelectionExactly() {
        val selection = "中 文\n&+"
        assertTrue(TelegramCopyPolicy.matchesNativeSelection(selection, StringBuilder(selection)))
        assertFalse(TelegramCopyPolicy.matchesNativeSelection(null, selection))
        assertFalse(TelegramCopyPolicy.matchesNativeSelection(selection, null))
        assertFalse(TelegramCopyPolicy.matchesNativeSelection(selection, "中 文 &+"))
        assertFalse(TelegramCopyPolicy.matchesNativeSelection(selection, "$selection "))
        assertFalse(TelegramCopyPolicy.matchesNativeSelection(selection, "中 文"))
    }

    @Test fun aSlowCopyCanOnlyUseAnExactNativeSelectionBeforeItsSourceExpires() {
        val selected = "第一行\n第二行"
        fun matches(candidate: String?, timestamp: Long, finished: Long = 1_100L) =
            TelegramCopyPolicy.matchesSlowNativeCopy(selected, candidate, timestamp, 1_000L, finished)
        assertTrue(matches(selected, 2_600L))
        assertTrue(matches(selected, 4_100L))
        assertFalse(matches("第一行 第二行", 2_600L))
        assertFalse(matches(null, 2_600L))
        assertFalse(TelegramCopyPolicy.matchesSlowNativeCopy(null, selected, 2_600L, 1_000L, 1_100L))
        assertFalse(matches(selected, 4_101L))
        assertFalse(matches(selected, 5_001L, finished = 3_000L))
        assertFalse(matches(selected, 1_099L))
        assertFalse(matches(selected, 2_600L, finished = 900L))
    }

    @Test fun manualCopyRequiresAWriteAfterThePromptAndNoLaterThanConfirmation() {
        assertTrue(TelegramCopyPolicy.isManualCopyCandidate(101, 100, 30_100))
        assertTrue(TelegramCopyPolicy.isManualCopyCandidate(30_100, 100, 30_100))
        assertFalse(TelegramCopyPolicy.isManualCopyCandidate(100, 100, 30_100))
        assertFalse(TelegramCopyPolicy.isManualCopyCandidate(30_101, 100, 30_100))
        assertFalse(TelegramCopyPolicy.isManualCopyCandidate(150, 100, 30_101))
        assertFalse(TelegramCopyPolicy.isManualCopyCandidate(100, 100, 99))
        assertFalse(TelegramCopyPolicy.isManualCopyCandidate(10, 0, 100))
    }

    private fun matches(pkg: String, label: String) = TelegramCopyPolicy.isCopyClick(
        pkg, "android.widget.LinearLayout", listOf(label), "Copy")
}
