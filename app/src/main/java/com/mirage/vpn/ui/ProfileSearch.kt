package com.mirage.vpn.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mirage.vpn.R
import com.mirage.vpn.data.ProfileProtocol
import com.mirage.vpn.data.VpnProfile

internal class ProfileSearch(
    query: String = "",
    protocol: ProfileProtocol? = null,
    favorites: Boolean = false,
    reachable: Boolean = false,
) {
    var query by mutableStateOf(query)
    var protocol by mutableStateOf(protocol)
    var favorites by mutableStateOf(favorites)
    var reachable by mutableStateOf(reachable)
    val filtering get() = query.isNotBlank() || protocol != null || favorites || reachable
    val isFavoritesOnly get() = favorites && query.isBlank() && protocol == null && !reachable

    fun clear() {
        query = ""
        clearFilters()
    }

    fun clearFilters() {
        protocol = null
        favorites = false
        reachable = false
    }

    companion object {
        val Saver = listSaver<ProfileSearch, Any>(
            save = { listOf(it.query, it.protocol?.name.orEmpty(), it.favorites, it.reachable) },
            restore = { values ->
                ProfileSearch(values[0] as String, ProfileProtocol.entries.find { it.name == values[1] },
                    values[2] as Boolean, values[3] as Boolean)
            },
        )
    }
}

internal enum class SearchEmptyState {
    NONE,
    NO_FAVORITES,
    NO_MATCHES,
}

internal fun resolveSearchEmptyState(
    empty: Boolean,
    filtering: Boolean,
    favorites: Boolean,
    hasAnyFavorites: Boolean,
    query: String,
    protocol: ProfileProtocol?,
    reachable: Boolean,
): SearchEmptyState = when {
    !empty || !filtering -> SearchEmptyState.NONE
    favorites && !hasAnyFavorites && query.isBlank() && protocol == null && !reachable ->
        SearchEmptyState.NO_FAVORITES
    else -> SearchEmptyState.NO_MATCHES
}

internal fun resolveSearchEmptyState(
    search: ProfileSearch,
    profiles: List<VpnProfile>,
    empty: Boolean,
): SearchEmptyState = resolveSearchEmptyState(
    empty = empty,
    filtering = search.filtering,
    favorites = search.favorites,
    hasAnyFavorites = profiles.any { it.isFavorite },
    query = search.query,
    protocol = search.protocol,
    reachable = search.reachable,
)

internal fun ProfileSearch.toggleFavoritesFilter() {
    favorites = !favorites
}

@Composable
internal fun rememberProfileSearch() = rememberSaveable(saver = ProfileSearch.Saver) { ProfileSearch() }

@Composable
internal fun ProfileSearchField(
    search: ProfileSearch,
    profiles: List<VpnProfile>,
    empty: Boolean,
    showSearchInput: Boolean = true,
) {
    val focus = LocalFocusManager.current
    val accent = ProfileStyle.accent
    val dim = ProfileStyle.dim
    var menu by rememberSaveable { mutableStateOf(false) }
    if (showSearchInput) {
        Row(Modifier.fillMaxWidth().heightIn(min = 50.dp)
            .background(ProfileStyle.surface, RoundedCornerShape(15.dp)).padding(start = 15.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_search), null, Modifier.size(21.dp), tint = dim)
            Spacer(Modifier.width(10.dp))
            val hint = "Профиль, адрес или подписка"
            BasicTextField(
                search.query, { search.query = it },
                Modifier.weight(1f).heightIn(min = 48.dp).semantics { contentDescription = hint },
                singleLine = true,
                textStyle = LocalTextStyle.current.copy(color = ProfileStyle.text, fontSize = 14.sp,
                    lineHeight = 18.sp, letterSpacing = 0.sp),
                cursorBrush = SolidColor(accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                decorationBox = { field ->
                    Box(Modifier.padding(vertical = 5.dp), contentAlignment = Alignment.CenterStart) {
                        if (search.query.isEmpty()) {
                            ProfileText(if (LocalDensity.current.fontScale > 1.5f) "Поиск" else hint, 14, dim)
                        }
                        field()
                    }
                },
            )
            if (search.query.isNotEmpty()) IconButton({ search.query = "" }) {
                Icon(painterResource(R.drawable.ic_close), "Очистить поиск", Modifier.size(19.dp), tint = dim)
            }
            Spacer(Modifier.width(8.dp))
            Spacer(Modifier.width(1.dp).height(20.dp).background(Color(0xff304054)))
            Box {
                IconButton({ focus.clearFocus(); menu = true }) {
                    Icon(painterResource(R.drawable.ic_tab_settings), "Фильтры", Modifier.offset(x = (-1).dp).size(20.dp), tint = accent)
                }
                val availableProtocols = remember(profiles) {
                    val present = profiles.mapTo(HashSet()) { it.protocol }
                    ProfileProtocol.entries.filter { it in present }
                }
                DropdownMenu(menu, { menu = false }, containerColor = ProfileStyle.surface) {
                    DropdownMenuItem(text = { ProfileText("Все протоколы", 14,
                        if (search.protocol == null) accent else ProfileStyle.text) },
                        onClick = { search.protocol = null; menu = false })
                    availableProtocols.forEach { type ->
                        DropdownMenuItem(text = { ProfileText(type.displayName, 14,
                            if (search.protocol == type) accent else ProfileStyle.text) },
                            onClick = { search.protocol = type; menu = false })
                    }
                    HorizontalDivider(color = ProfileStyle.line)
                    DropdownMenuItem(text = { ProfileText("Сбросить фильтры", 14, accent) },
                        onClick = { search.clearFilters(); menu = false })
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
    Box(Modifier.fillMaxWidth()) {
        HorizontalDivider(Modifier.align(Alignment.BottomCenter), color = ProfileStyle.line)
        FlowRow(Modifier.padding(horizontal = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Category("Все", !search.favorites && !search.reachable && search.protocol == null) {
                search.clearFilters()
            }
            Category("Избранные", search.favorites) { search.toggleFavoritesFilter() }
            Category("Доступные", search.reachable) { search.reachable = !search.reachable }
        }
    }
    search.protocol?.let { type ->
        InputChip(true, { search.protocol = null }, { Text(type.displayName) },
            trailingIcon = { Icon(painterResource(R.drawable.ic_close), "Снять фильтр протокола", Modifier.size(16.dp)) })
    }
    when (resolveSearchEmptyState(search, profiles, empty)) {
        SearchEmptyState.NONE -> Unit
        SearchEmptyState.NO_FAVORITES -> {
            ProfileText("В избранном пока нет серверов", 16, bold = true, modifier = Modifier.padding(top = 16.dp))
            ProfileText("Отметьте сервер звёздочкой", 14, ProfileStyle.dim, modifier = Modifier.padding(top = 4.dp))
            TextButton({ search.clearFilters(); focus.clearFocus() }) { Text("Показать все") }
        }
        SearchEmptyState.NO_MATCHES -> {
            ProfileText("Профили не найдены", 16, bold = true, modifier = Modifier.padding(top = 16.dp))
            TextButton({ search.clear(); focus.clearFocus() }) { Text("Сбросить поиск и фильтры") }
        }
    }
}

@Composable
private fun Category(label: String, checked: Boolean, toggle: () -> Unit) {
    val color by animateColorAsState(if (checked) ProfileStyle.accent else ProfileStyle.dim,
        tween(ProfileStyle.motion), label = "category")
    Box(Modifier.toggleable(checked, role = Role.Checkbox) { toggle() }.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
        contentAlignment = Alignment.Center) {
        ProfileText(label, 14, color, checked, Modifier.padding(vertical = 6.dp))
        if (checked) Spacer(Modifier.align(Alignment.BottomCenter).height(2.dp)
            .width(28.dp).background(color, CircleShape))
    }
}

@Composable
internal fun rememberCollapsedGroups(search: ProfileSearch) =
    rememberSaveable(search.query, search.protocol, search.favorites, search.reachable) {
        mutableStateOf(emptyList<String>())
    }
