package com.mirage.vpn.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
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

    fun clear() {
        query = ""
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

@Composable
internal fun rememberProfileSearch() = rememberSaveable(saver = ProfileSearch.Saver) { ProfileSearch() }

@Composable
internal fun ProfileSearchField(search: ProfileSearch, profiles: List<VpnProfile>, empty: Boolean) {
    val focus = LocalFocusManager.current
    OutlinedTextField(
        search.query, { search.query = it }, Modifier.fillMaxWidth().padding(top = 6.dp),
        placeholder = { Text("Профиль, адрес или группа") },
        singleLine = true,
        leadingIcon = { Icon(painterResource(R.drawable.ic_search), null) },
        trailingIcon = {
            if (search.query.isNotEmpty()) IconButton({ search.query = "" }) {
                Icon(painterResource(R.drawable.ic_close), "Очистить поиск")
            }
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        shape = MaterialTheme.shapes.medium,
    )
    Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
        FilterChip(search.favorites, { search.favorites = !search.favorites }, {
            Icon(painterResource(if (search.favorites) R.drawable.ic_star_filled else R.drawable.ic_star_outline),
                "Только избранные", Modifier.size(20.dp))
        })
        FilterChip(search.reachable, { search.reachable = !search.reachable }, { Text("Доступные") })
        ProfileProtocol.entries.filter { type -> profiles.any { it.protocol == type } }.forEach { type ->
            FilterChip(search.protocol == type, { search.protocol = type.takeUnless { search.protocol == it } },
                { Text(type.displayName) })
        }
    }
    if (empty && search.filtering) {
        Text("Профили не найдены", style = MaterialTheme.typography.titleMedium)
        TextButton({ search.clear(); focus.clearFocus() }) { Text("Сбросить поиск и фильтры") }
    }
}
