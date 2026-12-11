package com.mindtravel.reduction.checks.desktopwindows.http

import org.junit.Test

class ChatStreamRecoveryTest {
    @Test fun offlineTurnsAndHistoryWindow() = ChatStreamRecoveryContract.offlineTurnsAndHistoryWindow()

    @Test fun originalWireAndEpoch() = ChatStreamRecoveryContract.originalWireAndEpoch()

    @Test fun atomicSubscriptionOrdering() = ChatStreamRecoveryContract.atomicSubscriptionOrdering()

    @Test fun slowAndDisconnectedConsumers() = ChatStreamRecoveryContract.slowAndDisconnectedConsumers()

    @Test fun failedHistoryLeavesTaskStateAlone() = ChatStreamRecoveryContract.failedHistoryLeavesTaskStateAlone()

    @Test fun audioAndApprovalsAreNotReplayed() = ChatStreamRecoveryContract.audioAndApprovalsAreNotReplayed()
}
