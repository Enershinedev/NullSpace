package com.mirage.vpn.ui

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.*
import com.mirage.vpn.data.ProviderDetails
import com.mirage.vpn.data.SubscriptionGroup
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProviderCardUiTest {
    @Test fun providerActionsAcrossScreenSizes() {
        RuntimeEnvironment.setQualifiers("w320dp-h540dp-xhdpi")
        verify(1.8f, true, "Строка 🔔\n".repeat(12))
        RuntimeEnvironment.setQualifiers("w420dp-h900dp-xhdpi")
        verify(1f, false, "Строка 🔔\n".repeat(12))
        verify(1f, false, "Новое сообщение ".repeat(24))
    }

    private fun verify(scale: Float, amoled: Boolean, message: String) {
        RuntimeEnvironment.setFontScale(scale)
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val views = mutableListOf<ViewRootForTest>()
        ViewRootForTest.onViewCreatedCallback = { views.add(it) }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        fun settle() {
            repeat(12) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(24))
                views.filter { it.view.isAttachedToWindow }.forEach { it.measureAndLayoutForTest() }
            }
        }
        fun walk(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::walk)
        fun nodes() = views.filter { it.view.isAttachedToWindow }.flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
        fun find(text: String) = nodes().firstOrNull { n ->
            n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
        }
        fun click(text: String) {
            val node = checkNotNull(find(text)) { text }
            assertTrue(node.config[SemanticsActions.OnClick].action?.invoke() == true)
            settle()
        }
        val empty = SubscriptionGroup("g", "Длинное название ".repeat(4))
        val link = "https://example.org/help"
        var group by mutableStateOf(empty.copy(uploadBytes = 0, downloadBytes = 1024, totalBytes = 2048,
            expireEpochSec = 1, provider = ProviderDetails(message, supportUrl = link)))
        var updates = 0
        try {
            activity.setContent {
                NullSpaceTheme(0, amoled) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SubscriptionCard(Modifier, 10, true, group, emptyList(), false, false,
                            {}, { updates++ }, {}, {}, {}, {})
                    }
                }
            }
            settle()
            assertNotNull(find("Сообщение провайдера"))
            assertNotNull(find("1 КБ из 2 КБ"))
            assertNotNull(find("Подписка истекла"))
            assertNull(find("Страница подписки"))
            assertNull(shadowOf(activity).nextStartedActivity)
            val initialY = checkNotNull(find("Обновить")).positionInRoot.y
            click("Развернуть")
            val expandedY = checkNotNull(find("Обновить")).positionInRoot.y
            assertTrue("Expected expanded notice to move actions: $initialY -> $expandedY", expandedY > initialY)
            click("Свернуть")
            click("Подробнее")
            assertNotNull(find("Остаток"))
            click("Поддержка")
            val intent = shadowOf(activity).nextStartedActivity
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(link, intent.dataString)
            click("Обновить")
            assertEquals(1, updates)
            group = empty
            settle()
            for (label in listOf("Остаток", "Подробнее", "Сообщение провайдера", "Поддержка", "Срок не указан",
                "Подписка истекла", "Нет данных", "Лимит не указан")) assertNull(label, find(label))
            assertNotNull(find("Обновить"))
        } finally {
            controller.pause().stop().destroy()
            ViewRootForTest.onViewCreatedCallback = null
            RuntimeEnvironment.setFontScale(1f)
        }
    }
}
