package app.conduit.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The sent bubble with as much text as a share, a shortcut or screen text can carry. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi")
class LongUserMessageTest {
    @get:Rule val compose = createComposeRule()

    private fun show(text: String) = compose.setContent {
        ConduitTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) { MessageItem(ChatMessage("u1", Role.User, text)) }
        }
    }

    // One line of it is wider than Compose can lay out, which used to close the app.
    @Test fun `a message of 100000 characters is drawn`() {
        show("word ".repeat(20_000) + "end")
        compose.onNodeWithText("word end", substring = true).assertExists()
    }

    // Links and emphasis in this much text take seconds to lay out, so it is drawn as it was typed.
    @Test fun `long sent text is drawn plain and short sent text as Markdown`() {
        var text by mutableStateOf("**bold** " + "word ".repeat(1_000))
        compose.setContent { ConduitTheme { MessageItem(ChatMessage("u1", Role.User, text)) } }
        compose.onNodeWithText("**bold**", substring = true).assertDoesNotExist()
        // A formula splits the Markdown, but the message is as long.
        text = "**bold** " + "word ".repeat(2_000) + "\$x\$ " + "word ".repeat(2_000)
        compose.onNodeWithText("**bold**", substring = true).assertExists()
    }

    @Test fun `a short message keeps a bubble of its own width`() {
        show("Hello")
        assertTrue(compose.onNodeWithText("Hello").getUnclippedBoundsInRoot().width < 100.dp)
    }
}
