package com.mirage.vpn.ui

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import com.mirage.vpn.data.ProviderDetails
import com.mirage.vpn.data.SubscriptionGroup
import org.junit.Assert.*
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

internal class ProviderCardChecks(
    private val settle: () -> Unit,
    private val nodes: () -> List<SemanticsNode>,
    private val click: (String) -> Unit,
) {
    fun providerActionsAcrossScreenSizes() {
        RuntimeEnvironment.setQualifiers("w320dp-h540dp-xhdpi")
        verify(1.8f, true, "Строка 🔔\n".repeat(12))
        RuntimeEnvironment.setQualifiers("w420dp-h900dp-xhdpi")
        verify(1f, false, "Строка 🔔\n".repeat(12))
        verify(1f, false, "Новое сообщение ".repeat(24))
    }

    private fun verify(scale: Float, amoled: Boolean, message: String) {
        RuntimeEnvironment.setFontScale(scale)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        fun find(text: String) = nodes().firstOrNull { n ->
            n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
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
            RuntimeEnvironment.setFontScale(1f)
        }
    }
}
