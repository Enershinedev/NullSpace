package com.mirage.vpn.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import com.mirage.vpn.data.ProviderDetails
import com.mirage.vpn.parser.SubscriptionMetadata

@Composable
internal fun ProviderMessage(message: String) {
    if (message.isBlank()) return
    var expanded by rememberSaveable(message) { mutableStateOf(false) }
    val multiline = remember(message) { message.count { it == '\n' } >= 3 }
    var overflow by remember(message) { mutableStateOf(multiline) }
    val accent = ProfileStyle.accent
    Column(
        Modifier.fillMaxWidth().padding(vertical = 5.dp).clip(ProfileStyle.rowShape)
            .background(accent.copy(alpha = .065f)).padding(horizontal = 12.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        ProfileText("Сообщение провайдера", 12, accent, bold = true)
        Text(
            text = message,
            color = ProfileStyle.text,
            fontSize = 14.sp,
            lineHeight = 19.sp,
            letterSpacing = 0.sp,
            maxLines = if (expanded) Int.MAX_VALUE else 3,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { layout ->
                if (!expanded) {
                    overflow = multiline || layout.hasVisualOverflow ||
                        (layout.lineCount > 0 && layout.isLineEllipsized(layout.lineCount - 1))
                }
            },
        )
        if (overflow || expanded) {
            ProviderAction(if (expanded) "Свернуть" else "Развернуть") { expanded = !expanded }
        }
    }
}

internal fun ProviderDetails.actions() = listOfNotNull(
    supportUrl?.let { "Поддержка" to it },
    webPageUrl?.let { "Страница подписки" to it },
    announcementUrl?.let { "Объявление" to it },
).filter { SubscriptionMetadata.safeLink(it.second) != null }.distinctBy { it.second }

@Composable
internal fun ProviderLinks(provider: ProviderDetails) {
    val context = LocalContext.current
    val links = remember(provider) { provider.actions() }
    if (links.isEmpty()) return
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for ((label, link) in links) {
            ProviderAction(label) {
                val intent = Intent(Intent.ACTION_VIEW, link.toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
                try {
                    context.startActivity(intent)
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(context, "Нет приложения для открытия ссылки", Toast.LENGTH_SHORT).show()
                } catch (_: SecurityException) {
                    Toast.makeText(context, "Не удалось открыть ссылку", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}

@Composable
private fun ProviderAction(label: String, onClick: () -> Unit) {
    Box(Modifier.clip(ProfileStyle.rowShape).clickable(role = Role.Button, onClick = onClick)
        .sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(horizontal = 6.dp),
        contentAlignment = androidx.compose.ui.Alignment.Center) {
        ProfileText(label, 13, ProfileStyle.accent, bold = true)
    }
}
