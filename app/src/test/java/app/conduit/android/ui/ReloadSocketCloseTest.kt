package app.conduit.android.ui

import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.net.RpcSocketClosedException
import app.conduit.android.net.SocketState
import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.BotRosterSnapshot
import app.conduit.android.proto.ProjectSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReloadSocketCloseTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `BotsViewModel ignores mid-reload socket close until reconnect and reports real failures`() = runTest(dispatcher) {
        val bot = BotProfile(name = "furina", botTitle = "Furina")
        val conn = FakeConnection()
        val vm = BotsViewModel(conn)

        conn.state.value = SocketState.Closed
        conn.botRosterError = RpcSocketClosedException("socket is not open")
        advanceUntilIdle()
        assertTrue(vm.state.value.loading && !vm.state.value.loadFailed && vm.state.value.error == null)

        conn.botRosterError = null
        conn.botRosterResult = BotRosterSnapshot(bots = listOf(bot))
        conn.state.value = SocketState.Open
        conn.emitReconnected()
        advanceUntilIdle()
        assertEquals(listOf(bot), vm.state.value.roster)
        assertFalse(vm.state.value.loading || vm.state.value.loadFailed)

        for (err in listOf(RuntimeException("boom"), RpcSocketClosedException("closed while open"))) {
            conn.botRosterError = err
            vm.reload()
            advanceUntilIdle()
            assertTrue(!vm.state.value.loading && vm.state.value.loadFailed)
        }
    }

    @Test
    fun `ProjectsViewModel ignores mid-reload socket close until reconnect and reports real failures`() = runTest(dispatcher) {
        val project = ProjectSummary(id = "proj-1", title = "Conduit")
        val conn = FakeConnection()
        val vm = ProjectsViewModel(conn, InMemoryCredentialStore())

        conn.state.value = SocketState.Closed
        conn.projectsError = RpcSocketClosedException("socket is not open")
        advanceUntilIdle()
        assertTrue(vm.state.value.loading && !vm.state.value.loadFailed && vm.state.value.error == null)

        conn.projectsError = null
        conn.projectsResult = listOf(project)
        conn.state.value = SocketState.Open
        conn.emitReconnected()
        advanceUntilIdle()
        assertEquals(listOf(project), vm.state.value.projects)
        assertFalse(vm.state.value.loading || vm.state.value.loadFailed)

        vm.refresh()
        conn.state.value = SocketState.Closed
        conn.projectsError = RpcSocketClosedException("socket closed")
        advanceUntilIdle()
        assertTrue(vm.state.value.loading && !vm.state.value.loadFailed && vm.state.value.error == null)

        conn.state.value = SocketState.Open
        for (err in listOf(RuntimeException("boom"), RpcSocketClosedException("closed while open"))) {
            conn.projectsError = err
            vm.reload()
            advanceUntilIdle()
            assertTrue(!vm.state.value.loading && vm.state.value.loadFailed)
        }
    }
}
