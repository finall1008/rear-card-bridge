package dev.finall.rearcardbridge.module

import dev.finall.rearcardbridge.module.install.InstallManager
import dev.finall.rearcardbridge.module.install.InstallOp
import dev.finall.rearcardbridge.module.install.InstallTask
import dev.finall.rearcardbridge.module.install.InstallTaskState
import dev.finall.rearcardbridge.module.install.isManagerCardConfirmedByTasks
import dev.finall.rearcardbridge.root.RootCardInstaller
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagerCardBootstrapTest {
    private fun task(
        id: String,
        cardId: String,
        state: InstallTaskState,
        resultCode: String? = null,
    ) = InstallTask(
        taskId = id,
        op = InstallOp.INSTALL,
        groupId = cardId,
        cardId = cardId,
        cardName = InstallManager.MANAGER_CARD_NAME,
        resourceRevision = 1L,
        stagingPath = "/data/local/tmp/rearcard-staging/$id",
        createdAt = 100L,
        updatedAt = 200L,
        state = state,
        resultCode = resultCode,
        resultMessage = null,
    )

    @Test
    fun `detects already-exists result code from root relay output`() {
        assertTrue(RootCardInstaller.isAlreadyExists("RESULT=-6\n"))
        assertTrue(RootCardInstaller.isAlreadyExists("log line\nRESULT=-6\n"))
        assertFalse(RootCardInstaller.isAlreadyExists("RESULT=0\n"))
        assertFalse(RootCardInstaller.isAlreadyExists("RESULT=-8\n"))
        assertFalse(RootCardInstaller.isAlreadyExists(""))
    }

    @Test
    fun `confirms manager card when manager task succeeds or reports duplicate`() {
        assertTrue(
            isManagerCardConfirmedByTasks(
                listOf(task("t1", InstallManager.MANAGER_CARD_ID, InstallTaskState.SUCCEEDED, "OK")),
            ),
        )
        assertTrue(
            isManagerCardConfirmedByTasks(
                listOf(task("t2", InstallManager.MANAGER_CARD_ID, InstallTaskState.FAILED, "INSERT_-6")),
            ),
        )
    }

    @Test
    fun `does not confirm manager card from pending tasks or root module installs`() {
        assertFalse(
            isManagerCardConfirmedByTasks(
                listOf(
                    task("t1", InstallManager.MANAGER_CARD_ID, InstallTaskState.PENDING),
                    task("t2", InstallManager.MANAGER_CARD_ID, InstallTaskState.CLAIMED),
                    task("t3", InstallManager.MANAGER_CARD_ID, InstallTaskState.FAILED, "STAGE_COPY_FAILED"),
                    task("t4", "finall-card-dev.finall.hoyolab", InstallTaskState.SUCCEEDED, "OK"),
                ),
            ),
        )
    }
}
