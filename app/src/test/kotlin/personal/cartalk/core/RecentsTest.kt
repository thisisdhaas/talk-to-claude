package personal.cartalk.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RecentsTest {
    private fun row(title: String, top: Int, subtitle: String? = null) =
        UiNode(clickable = true, left = 0, top = top, right = 900, bottom = top + 120).apply {
            add(UiNode(title, left = 40, top = top + 10, right = 800, bottom = top + 60))
            subtitle?.let { add(UiNode(it, left = 40, top = top + 60, right = 800, bottom = top + 110)) }
        }

    private fun drawer(vararg chats: String): ClaudeScreen {
        val root = UiNode(right = 1080, bottom = 2400)
        root.add(UiNode(label = "Close menu", clickable = true, left = 900, top = 40, right = 1000, bottom = 140))
        root.add(row("New chat", 200))
        root.add(row("Chats", 330))
        root.add(row("Projects", 460))
        root.add(UiNode("Recents", left = 40, top = 600, right = 400, bottom = 660))
        chats.forEachIndexed { i, title -> root.add(row(title, 700 + i * 130)) }
        return ClaudeScreen(listOf(root))
    }

    @Test fun `recent chats are the rows under Recents, newest first, at most five`() {
        val screen = drawer("Trip plan", "Tax questions", "Garden", "Bug in parser", "Birthday", "Old one")
        assertEquals(listOf("Trip plan", "Tax questions", "Garden", "Bug in parser", "Birthday"), screen.recentChats)
    }

    @Test fun `no Recents heading, no list`() {
        val root = UiNode(right = 1080, bottom = 2400).add(row("Something", 300))
        assertNull(ClaudeScreen(listOf(root)).recentChats)
    }

    @Test fun `a chat is found by its title`() {
        val screen = drawer("Trip plan", "Garden")
        assertEquals("Garden", screen.item("Garden")?.children?.first()?.text)
        assertNull(screen.item("Nope"))
    }

    @Test fun `code sessions are rows above the message box`() {
        val root = UiNode(right = 1080, bottom = 2400)
        root.add(UiNode(label = "Open menu", clickable = true, left = 20, top = 40, right = 140, bottom = 160))
        root.add(row("Fix flaky test", 300, "second-moment-ai/shmem"))
        root.add(row("Add dark mode", 430, "me/app"))
        root.add(UiNode("Describe a task", editable = true, left = 40, top = 2100, right = 900, bottom = 2250))
        root.add(UiNode(label = "Send", clickable = true, left = 920, top = 2120, right = 1040, bottom = 2240))
        val screen = ClaudeScreen(listOf(root))
        assertEquals(listOf("Fix flaky test", "Add dark mode"), screen.codeSessions)
        assertEquals("Describe a task", screen.composer?.text)
        assertEquals("Send", screen.sendButton?.label)
    }

    @Test fun `using a session moves it to the top`() {
        val recents = Recents()
        recents.saw(Kind.CODE, listOf("a", "b", "c"))
        recents.used(Kind.CODE, "c")
        assertEquals(listOf("c", "a", "b"), recents.of(Kind.CODE))
        assertEquals(listOf<String>(), recents.of(Kind.CHAT))
    }
}
