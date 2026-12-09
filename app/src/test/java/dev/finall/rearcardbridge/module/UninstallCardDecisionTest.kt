package dev.finall.rearcardbridge.module

import dev.finall.rearcardbridge.module.install.InstallOp
import dev.finall.rearcardbridge.module.install.InstallTask
import dev.finall.rearcardbridge.module.install.InstallTaskState
import dev.finall.rearcardbridge.module.install.shouldRemoveCardOnUninstall
import dev.finall.rearcardbridge.root.RootCardInstaller
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UninstallCardDecisionTest {
    private val cardId = "finall-card-dev.finall.aitoken"

    private fun task(
        id: String,
        op: InstallOp,
        state: InstallTaskState,
        createdAt: Long,
        updatedAt: Long = createdAt,
        targetCardId: String = cardId,
    ) = InstallTask(
        taskId = id,
        op = op,
        groupId = "dev.finall.rearcardbridge:dev.finall.aitoken",
        cardId = targetCardId,
        cardName = "AI 用量背屏",
        resourceRevision = 1L,
        stagingPath = null,
        createdAt = createdAt,
        updatedAt = updatedAt,
        state = state,
        resultCode = null,
        resultMessage = null,
    )

    @Test
    fun `removes card when installed snapshot exists`() {
        assertTrue(shouldRemoveCardOnUninstall(cardInstalled = true, tasks = emptyList(), cardId = cardId))
    }

    @Test
    fun `skips removal when latest succeeded task is REMOVE and snapshot is gone`() {
        val tasks = listOf(
            task("t1", InstallOp.INSTALL, InstallTaskState.SUCCEEDED, createdAt = 100L),
            task("t2", InstallOp.REMOVE, InstallTaskState.SUCCEEDED, createdAt = 200L),
        )
        assertFalse(shouldRemoveCardOnUninstall(cardInstalled = false, tasks = tasks, cardId = cardId))
    }

    @Test
    fun `skips removal when only FAILED or PENDING install tasks exist`() {
        val tasks = listOf(
            task("t1", InstallOp.INSTALL, InstallTaskState.FAILED, createdAt = 100L),
            task("t2", InstallOp.INSTALL, InstallTaskState.PENDING, createdAt = 200L),
            task("t3", InstallOp.UPDATE, InstallTaskState.FAILED, createdAt = 300L),
        )
        assertFalse(shouldRemoveCardOnUninstall(cardInstalled = false, tasks = tasks, cardId = cardId))
    }

    @Test
    fun `removes card when an install or update task is currently CLAIMED`() {
        val tasks = listOf(
            task("t1", InstallOp.REMOVE, InstallTaskState.SUCCEEDED, createdAt = 100L),
            task("t2", InstallOp.INSTALL, InstallTaskState.CLAIMED, createdAt = 200L),
        )
        assertTrue(shouldRemoveCardOnUninstall(cardInstalled = false, tasks = tasks, cardId = cardId))
    }

    @Test
    fun `removes card when latest succeeded task is INSTALL without local snapshot`() {
        val tasks = listOf(
            task("t1", InstallOp.INSTALL, InstallTaskState.SUCCEEDED, createdAt = 100L),
            task("t2", InstallOp.INSTALL, InstallTaskState.SUCCEEDED, createdAt = 200L, targetCardId = "finall-card-other"),
        )
        assertTrue(shouldRemoveCardOnUninstall(cardInstalled = false, tasks = tasks, cardId = cardId))
    }

    @Test
    fun `removes card when reinstalled after prior REMOVE`() {
        val tasks = listOf(
            task("t1", InstallOp.INSTALL, InstallTaskState.SUCCEEDED, createdAt = 100L),
            task("t2", InstallOp.REMOVE, InstallTaskState.SUCCEEDED, createdAt = 200L),
            task("t3", InstallOp.INSTALL, InstallTaskState.SUCCEEDED, createdAt = 300L),
        )
        assertTrue(shouldRemoveCardOnUninstall(cardInstalled = false, tasks = tasks, cardId = cardId))
    }

    @Test
    fun `treats exit 0 RESULT=0 and missing-card RESULT=-8 as successful remove`() {
        assertTrue(RootCardInstaller.isRemoveSuccess(0, "RESULT=0\n"))
        assertTrue(RootCardInstaller.isRemoveSuccess(1, "RESULT=-8\n"))
        assertFalse(RootCardInstaller.isRemoveSuccess(1, "RESULT=-4\n"))
        assertFalse(RootCardInstaller.isRemoveSuccess(2, "RELAY_TOKEN mismatch\n"))
        assertFalse(RootCardInstaller.isRemoveSuccess(1, ""))
    }
}
