package app.conduit.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionSetupFlowTest {
    @Test
    fun `starts on the dashboard question`() {
        val f = SetupFlow()
        assertEquals(SetupStep.DASHBOARD, f.step)
        assertEquals(1, f.progressStep)
        assertFalse(f.canGoBack)
        assertNull(f.prompt)
    }

    @Test
    fun `yes moves on, no and unknown stay with guidance until confirmed`() {
        assertEquals(SetupStep.ACCESS_METHOD, SetupFlow().answerDashboard(SetupAnswer.YES).step)
        val no = SetupFlow().answerDashboard(SetupAnswer.NO)
        assertEquals(SetupStep.DASHBOARD, no.step)
        assertEquals(SetupPrompt.DASHBOARD_NOT_RUNNING, no.prompt)
        val unknown = SetupFlow().answerDashboard(SetupAnswer.UNKNOWN)
        assertEquals(SetupPrompt.DASHBOARD_UNKNOWN, unknown.prompt)
        val ready = no.confirmDashboardReady()
        assertEquals(SetupStep.ACCESS_METHOD, ready.step)
        assertEquals(SetupAnswer.NO, ready.dashboardAnswer)
        assertEquals(2, ready.progressStep)
    }

    @Test
    fun `each access method opens its branch and its prompt`() {
        val at = SetupFlow().answerDashboard(SetupAnswer.YES)
        assertEquals(SetupStep.LAN, at.selectMethod(AccessMethod.LAN).step)
        assertEquals(SetupPrompt.LAN_DETAILS, at.selectMethod(AccessMethod.LAN).prompt)
        assertEquals(SetupPrompt.TAILSCALE_SERVE, at.selectMethod(AccessMethod.TAILSCALE).prompt)
        assertEquals(SetupStep.CLOUDFLARE, at.selectMethod(AccessMethod.CLOUDFLARE).step)
        assertEquals(SetupPrompt.CLOUDFLARE_TUNNEL, at.selectMethod(AccessMethod.CLOUDFLARE).prompt)
        assertEquals(SetupPrompt.REVERSE_PROXY_DETAILS, at.selectMethod(AccessMethod.REVERSE_PROXY).prompt)
    }

    @Test
    fun `details ready opens the address form, and back unwinds`() {
        assertEquals(SetupStep.DASHBOARD, SetupFlow().confirmDetailsReady().step)
        val branch = SetupFlow().answerDashboard(SetupAnswer.YES).selectMethod(AccessMethod.TAILSCALE)
        assertEquals(AccessMethod.TAILSCALE, branch.draft.accessMethod)
        val form = branch.confirmDetailsReady()
        assertEquals(SetupStep.CONNECTION_DETAILS, form.step)
        assertTrue(form.canGoBack)
        assertEquals(SetupStep.TAILSCALE, form.back().step)
        assertEquals(SetupStep.DASHBOARD, form.back().back().back().step)
        assertEquals(SetupStep.DASHBOARD, form.back().back().back().back().step)
    }

    @Test
    fun `submitting the address form validates before the hand off`() {
        val form = SetupFlow().answerDashboard(SetupAnswer.YES).selectMethod(AccessMethod.LAN).confirmDetailsReady()
        val invalid = form.submitDetails()
        assertEquals(SetupStep.CONNECTION_DETAILS, invalid.step)
        assertEquals(ConnectionSetupValidationError.INVALID_HOST, invalid.validationError)
        assertNull(invalid.builtAddress)

        val filled = invalid.updateDraft(invalid.draft.copy(lan = ConnectionSetupEndpoint("10.0.0.5", "9119")))
        assertNull(filled.validationError)
        assertEquals("http://10.0.0.5:9119", filled.builtAddress)
        val testing = filled.submitDetails()
        assertEquals(SetupStep.CONNECTION_TEST, testing.step)
        assertEquals("http://10.0.0.5:9119", testing.builtAddress)
        // Back from the test returns to the filled form.
        assertEquals("10.0.0.5", testing.back().draft.lan.host)
    }

    @Test
    fun `typed credentials open the credentials step before the test`() {
        val form = SetupFlow().answerDashboard(SetupAnswer.YES).selectMethod(AccessMethod.LAN)
            .confirmDetailsReady()
            .updateDraft(
                ConnectionSetupDraft(
                    accessMethod = AccessMethod.LAN,
                    lan = ConnectionSetupEndpoint("10.0.0.5", "9119"),
                    username = "ana",
                ),
            )
        val credentials = form.submitDetails()
        assertEquals(SetupStep.LOGIN_CREDENTIALS, credentials.step)
        val missing = credentials.submitCredentials()
        assertEquals(SetupStep.LOGIN_CREDENTIALS, missing.step)
        assertEquals(ConnectionSetupValidationError.CREDENTIALS_REQUIRED, missing.validationError)
        val ready = missing.updateCredentials("ana", "s3cret").submitCredentials()
        assertEquals(SetupStep.CONNECTION_TEST, ready.step)
    }

    @Test
    fun `a staged test success moves to review and stale generations are ignored`() {
        val flow = SetupFlow().answerDashboard(SetupAnswer.YES).selectMethod(AccessMethod.TAILSCALE)
            .confirmDetailsReady()
            .updateDraft(ConnectionSetupDraft(accessMethod = AccessMethod.TAILSCALE, tailscale = ConnectionSetupEndpoint("100.64.0.9", "9119"), tailscaleScheme = ConnectionSetupScheme.HTTPS))
            .submitDetails()
        val running = flow.beginTest()
        val gen = running.testGeneration
        val other = running.copy(testGeneration = gen + 1)
        // A stale generation changes nothing.
        assertEquals(other, other.applyTestEvent(ConnectionSetupTestEvent.Started(ConnectionSetupTestStage.SERVER), gen))
        val progressed = running
            .applyTestEvent(ConnectionSetupTestEvent.Started(ConnectionSetupTestStage.SERVER), gen)
            .applyTestEvent(ConnectionSetupTestEvent.Succeeded(ConnectionSetupTestStage.SERVER), gen)
            .applyTestEvent(ConnectionSetupTestEvent.Started(ConnectionSetupTestStage.DASHBOARD), gen)
            .applyTestEvent(ConnectionSetupTestEvent.Succeeded(ConnectionSetupTestStage.DASHBOARD), gen)
            .applyTestEvent(ConnectionSetupTestEvent.Started(ConnectionSetupTestStage.AUTHENTICATION), gen)
        assertEquals(SetupStep.CONNECTION_TEST, progressed.step)
        assertFalse(progressed.testValidated)
        val reviewed = progressed.applyTestEvent(
            ConnectionSetupTestEvent.RequiresInteractiveSignIn(ConnectionSetupTestStage.AUTHENTICATION, null, legacy = true),
            gen,
        )
        assertEquals(SetupStep.REVIEW, reviewed.step)
        assertTrue(reviewed.testValidated)
        // Interactive outcome hands off the address without needing a password.
        assertEquals("https://100.64.0.9:9119", reviewed.acceptedResult().getOrNull()?.serverURL)
        assertEquals("https://100.64.0.9:9119", reviewed.complete()?.serverURL)
    }

    @Test
    fun `a terminal event cannot skip the earlier stages`() {
        val flow = SetupFlow().answerDashboard(SetupAnswer.YES).selectMethod(AccessMethod.LAN)
            .confirmDetailsReady()
            .updateDraft(ConnectionSetupDraft(accessMethod = AccessMethod.LAN, lan = ConnectionSetupEndpoint("10.0.0.5", "9119")))
            .submitDetails()
        val running = flow.beginTest()
        val gen = running.testGeneration
        val early = running.applyTestEvent(
            ConnectionSetupTestEvent.RequiresInteractiveSignIn(ConnectionSetupTestStage.DASHBOARD, null, legacy = true),
            gen,
        )
        assertEquals(SetupStep.CONNECTION_TEST, early.step)
        assertFalse(early.testValidated)
        assertFalse(early.canUseSettings)
        assertFalse(early.testState.requiresInteractiveOrToken)
    }

    @Test
    fun `back from review skips the auto running test step`() {
        val flow = SetupFlow().answerDashboard(SetupAnswer.YES).selectMethod(AccessMethod.LAN)
            .confirmDetailsReady()
            .updateDraft(ConnectionSetupDraft(accessMethod = AccessMethod.LAN, lan = ConnectionSetupEndpoint("10.0.0.5", "9119")))
            .submitDetails()
        val running = flow.beginTest()
        val gen = running.testGeneration
        val reviewed = running
            .applyTestEvent(ConnectionSetupTestEvent.Started(ConnectionSetupTestStage.SERVER), gen)
            .applyTestEvent(ConnectionSetupTestEvent.Succeeded(ConnectionSetupTestStage.SERVER), gen)
            .applyTestEvent(ConnectionSetupTestEvent.Started(ConnectionSetupTestStage.DASHBOARD), gen)
            .applyTestEvent(ConnectionSetupTestEvent.Succeeded(ConnectionSetupTestStage.DASHBOARD), gen)
            .applyTestEvent(ConnectionSetupTestEvent.Started(ConnectionSetupTestStage.AUTHENTICATION), gen)
            .applyTestEvent(ConnectionSetupTestEvent.RequiresInteractiveSignIn(ConnectionSetupTestStage.AUTHENTICATION, null, legacy = false), gen)
        assertEquals(SetupStep.REVIEW, reviewed.step)
        // Back lands on the form (not the auto-running test), with the test reset.
        val back = reviewed.back()
        assertEquals(SetupStep.CONNECTION_DETAILS, back.step)
        assertFalse(back.testValidated)
        assertEquals(ConnectionSetupTestState(), back.testState)
        // Edit from Review also truncates to the owning step.
        assertEquals(SetupStep.CONNECTION_DETAILS, reviewed.editAfterReview(SetupStep.CONNECTION_DETAILS).step)
    }

    @Test
    fun `clearing both credential fields allows a credential-less test`() {
        val form = SetupFlow().answerDashboard(SetupAnswer.YES).selectMethod(AccessMethod.LAN)
            .confirmDetailsReady()
            .updateDraft(
                ConnectionSetupDraft(
                    accessMethod = AccessMethod.LAN,
                    lan = ConnectionSetupEndpoint("10.0.0.5", "9119"),
                    username = "ana",
                    password = "x",
                ),
            )
        val credentials = form.submitDetails()
        assertEquals(SetupStep.LOGIN_CREDENTIALS, credentials.step)
        // Half-filled still errors.
        val half = credentials.updateCredentials("ana", "").submitCredentials()
        assertEquals(SetupStep.LOGIN_CREDENTIALS, half.step)
        assertEquals(ConnectionSetupValidationError.CREDENTIALS_REQUIRED, half.validationError)
        // Both cleared: a deliberate credential-less test is allowed.
        val cleared = credentials.updateCredentials("", "").submitCredentials()
        assertEquals(SetupStep.CONNECTION_TEST, cleared.step)
        assertEquals("", cleared.draft.username)
    }

    @Test
    fun `credentials required stays on the test screen and offers the credentials step`() {
        val flow = SetupFlow().answerDashboard(SetupAnswer.YES).selectMethod(AccessMethod.LAN)
            .confirmDetailsReady()
            .updateDraft(ConnectionSetupDraft(accessMethod = AccessMethod.LAN, lan = ConnectionSetupEndpoint("10.0.0.5", "9119")))
            .submitDetails()
        val running = flow.beginTest()
        val gen = running.testGeneration
        val restarted = running.beginTest()
        assertEquals(gen + 1, restarted.testGeneration)
        assertEquals(ConnectionSetupTestState(), restarted.testState)
        val stuck = running
            .applyTestEvent(ConnectionSetupTestEvent.Started(ConnectionSetupTestStage.SERVER), gen)
            .applyTestEvent(ConnectionSetupTestEvent.Succeeded(ConnectionSetupTestStage.SERVER), gen)
            .applyTestEvent(ConnectionSetupTestEvent.Started(ConnectionSetupTestStage.DASHBOARD), gen)
            .applyTestEvent(ConnectionSetupTestEvent.Succeeded(ConnectionSetupTestStage.DASHBOARD), gen)
            .applyTestEvent(ConnectionSetupTestEvent.Started(ConnectionSetupTestStage.AUTHENTICATION), gen)
            .applyTestEvent(ConnectionSetupTestEvent.RequiresCredentials(ConnectionSetupTestStage.AUTHENTICATION), gen)
        assertEquals(SetupStep.CONNECTION_TEST, stuck.step)
        assertFalse(stuck.canUseSettings)
        assertNull(stuck.complete())
        val edit = stuck.editAfterFailedTest(SetupStep.LOGIN_CREDENTIALS)
        assertEquals(SetupStep.LOGIN_CREDENTIALS, edit.step)
        assertEquals(SetupStep.CONNECTION_DETAILS, edit.back().step)
    }

    @Test
    fun `a failure offers edit for the step that owns the inputs`() {
        val flow = SetupFlow().answerDashboard(SetupAnswer.YES).selectMethod(AccessMethod.LAN)
            .confirmDetailsReady()
            .updateDraft(ConnectionSetupDraft(accessMethod = AccessMethod.LAN, lan = ConnectionSetupEndpoint("10.0.0.5", "9119")))
            .submitDetails()
        val running = flow.beginTest()
        val gen = running.testGeneration
        val failed = running
            .applyTestEvent(ConnectionSetupTestEvent.Started(ConnectionSetupTestStage.SERVER), gen)
            .applyTestEvent(ConnectionSetupTestEvent.Failed(ConnectionSetupTestStage.SERVER, ConnectionSetupTestFailure.NETWORK), gen)
        assertEquals(ConnectionSetupTestStage.SERVER, failed.testState.failedStage)
        assertEquals(ConnectionSetupTestFailure.NETWORK, failed.testState.failedFailure)
        assertTrue(failed.testState.failedFailure!!.offersRetry)
        val backToDetails = failed.editAfterFailedTest(SetupStep.CONNECTION_DETAILS)
        assertEquals(SetupStep.CONNECTION_DETAILS, backToDetails.step)
        assertEquals("10.0.0.5", backToDetails.draft.lan.host)
        // Editing the draft invalidates a previous test run.
        val newer = backToDetails.updateDraft(backToDetails.draft.copy(lan = ConnectionSetupEndpoint("10.0.0.6", "9119")))
        assertTrue(newer.testGeneration > failed.testGeneration)
    }

    @Test
    fun `prompts keep authentication on and never ask to open a port`() {
        for (p in SetupPrompt.entries) {
            assertTrue(p.name, p.text.contains("authentication", ignoreCase = true))
            assertFalse(p.name, p.text.contains("public IP", ignoreCase = true))
            assertFalse(p.name, p.text.contains("open port", ignoreCase = true))
        }
        assertTrue(SetupPrompt.DASHBOARD_NOT_RUNNING.text.contains("Do not disable authentication"))
    }
}
