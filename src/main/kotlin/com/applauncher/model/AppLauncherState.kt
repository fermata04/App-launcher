package com.applauncher.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import com.applauncher.util.AppLogger
import com.applauncher.util.IconExtractor
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermission

enum class SortMode {
    MANUAL, NAME_ASC, NAME_DESC
}

@kotlinx.serialization.Serializable
enum class ViewMode { LIST, GRID }

@kotlinx.serialization.Serializable
data class AppSettings(
    val viewMode: ViewMode = ViewMode.LIST
)

class AppLauncherState {
    private val configFile = File(System.getProperty("user.home"), ".applauncher/apps.json")
    private val settingsFile = File(System.getProperty("user.home"), ".applauncher/settings.json")
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    private val _viewMode = MutableStateFlow(ViewMode.LIST)
    val viewMode: StateFlow<ViewMode> = _viewMode.asStateFlow()

    private val _apps = MutableStateFlow<List<AppEntry>>(emptyList())
    val apps: StateFlow<List<AppEntry>> = _apps.asStateFlow()

    private val _dragState = MutableStateFlow<DragState?>(null)
    val dragState: StateFlow<DragState?> = _dragState.asStateFlow()

    private val _sortMode = MutableStateFlow(SortMode.MANUAL)
    val sortMode: StateFlow<SortMode> = _sortMode.asStateFlow()

    private val _selectedTag = MutableStateFlow<String?>(null)
    val selectedTag: StateFlow<String?> = _selectedTag.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    // Derived: all unique tags across all apps
    private val _allTags = MutableStateFlow<List<String>>(emptyList())
    val allTags: StateFlow<List<String>> = _allTags.asStateFlow()

    // Derived: filtered + sorted list for display
    private val _displayApps = MutableStateFlow<List<AppEntry>>(emptyList())
    val displayApps: StateFlow<List<AppEntry>> = _displayApps.asStateFlow()

    // Derived: top 5 most recently launched apps (unfiltered)
    private val _recentApps = MutableStateFlow<List<AppEntry>>(emptyList())
    val recentApps: StateFlow<List<AppEntry>> = _recentApps.asStateFlow()

    init {
        loadApps()
        loadSettings()
        updateDerived()
    }

    private fun updateDerived() {
        // Update allTags
        _allTags.value = _apps.value
            .flatMap { it.tags }
            .distinct()
            .sorted()

        // Update displayApps
        var filtered = _selectedTag.value?.let { tag ->
            _apps.value.filter { it.tags.contains(tag) }
        } ?: _apps.value

        val query = _searchQuery.value
        if (query.isNotBlank()) {
            filtered = filtered.filter { it.name.contains(query, ignoreCase = true) }
        }

        _displayApps.value = when (_sortMode.value) {
            SortMode.MANUAL -> filtered
            SortMode.NAME_ASC -> filtered.sortedBy { it.name.lowercase() }
            SortMode.NAME_DESC -> filtered.sortedByDescending { it.name.lowercase() }
        }
        _recentApps.value = _apps.value
            .filter { it.lastLaunchedAt != null }
            .sortedByDescending { it.lastLaunchedAt }
            .take(5)
    }

    private fun loadApps() {
        if (configFile.exists()) {
            try {
                _apps.value = json.decodeFromString<List<AppEntry>>(configFile.readText())
                return
            } catch (e: Exception) {
                AppLogger.error("Failed to load apps from ${configFile.path}", e)
            }
        }
        // 本体が壊れている場合はバックアップから復元する
        val backup = backupFile(configFile)
        try {
            if (backup.exists()) {
                _apps.value = json.decodeFromString<List<AppEntry>>(backup.readText())
                AppLogger.warn("Recovered apps from backup ${backup.path}")
            }
        } catch (e: Exception) {
            AppLogger.error("Failed to load apps from backup ${backup.path}", e)
        }
    }

    private fun backupFile(file: File): File =
        File(file.parentFile, file.name + ".bak")

    /**
     * 一時ファイルへ書いてからリネームする事で、書き込み中に落ちても
     * 既存ファイルが壊れないようにする（可能ならアトミックリネーム）。
     */
    private fun writeFileAtomic(file: File, content: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(content)
        try {
            Files.move(
                tmp.toPath(), file.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
            )
        } catch (e: Exception) {
            // ATOMIC_MOVE 非対応のファイルシステムでは通常のリネームにフォールバック
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun saveApps() {
        try {
            configFile.parentFile?.mkdirs()
            // 上書き前にバックアップを残す（破損時の復元用）
            if (configFile.exists()) {
                runCatching {
                    configFile.copyTo(backupFile(configFile), overwrite = true)
                }
            }
            writeFileAtomic(configFile, json.encodeToString(_apps.value))
            setFilePermissionsOwnerOnly(configFile)
        } catch (e: Exception) {
            AppLogger.error("Failed to save apps to ${configFile.path}", e)
        }
    }

    private fun loadSettings() {
        try {
            if (settingsFile.exists()) {
                val settings = json.decodeFromString<AppSettings>(settingsFile.readText())
                _viewMode.value = settings.viewMode
            }
        } catch (e: Exception) {
            AppLogger.warn("Failed to load settings from ${settingsFile.path}", e)
        }
    }

    private fun saveSettings() {
        try {
            settingsFile.parentFile?.mkdirs()
            writeFileAtomic(settingsFile, json.encodeToString(AppSettings(viewMode = _viewMode.value)))
            setFilePermissionsOwnerOnly(settingsFile)
        } catch (e: Exception) {
            AppLogger.error("Failed to save settings to ${settingsFile.path}", e)
        }
    }

    private fun setFilePermissionsOwnerOnly(file: File) {
        try {
            val path = file.toPath()
            val fileStore = Files.getFileStore(path)
            if (fileStore.supportsFileAttributeView(AclFileAttributeView::class.java)) {
                // Windows: ACL で所有者のみ読み書き可能に設定
                val aclView = Files.getFileAttributeView(path, AclFileAttributeView::class.java)
                val owner = aclView.owner
                val aclEntry = AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(owner)
                    .setPermissions(
                        AclEntryPermission.READ_DATA,
                        AclEntryPermission.WRITE_DATA,
                        AclEntryPermission.APPEND_DATA,
                        AclEntryPermission.READ_NAMED_ATTRS,
                        AclEntryPermission.WRITE_NAMED_ATTRS,
                        AclEntryPermission.READ_ATTRIBUTES,
                        AclEntryPermission.WRITE_ATTRIBUTES,
                        AclEntryPermission.READ_ACL,
                        AclEntryPermission.SYNCHRONIZE,
                        AclEntryPermission.DELETE
                    )
                    .build()
                aclView.acl = listOf(aclEntry)
            } else if (fileStore.supportsFileAttributeView("posix")) {
                // Unix: POSIX パーミッションで所有者のみ
                Files.setPosixFilePermissions(path, setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE
                ))
            }
        } catch (e: Exception) {
            AppLogger.warn("Failed to set file permissions on ${file.path}", e)
        }
    }

    /** 追加に成功したら true。同じパスが既に登録済みなら false。 */
    fun addApp(entry: AppEntry): Boolean {
        if (_apps.value.any { it.path.equals(entry.path, ignoreCase = true) }) return false
        _apps.value = _apps.value + entry
        saveApps()
        updateDerived()
        return true
    }

    /** 削除の取り消し用: 指定インデックスにエントリを戻す。 */
    fun insertAppAt(entry: AppEntry, index: Int) {
        val list = _apps.value.toMutableList()
        list.add(index.coerceIn(0, list.size), entry)
        _apps.value = list
        saveApps()
        updateDerived()
    }

    fun removeApp(id: String) {
        val entry = _apps.value.firstOrNull { it.id == id }
        _apps.value = _apps.value.filter { it.id != id }
        if (entry != null) IconExtractor.evict(entry.path)
        saveApps()
        updateDerived()
    }

    fun updateApp(entry: AppEntry) {
        _apps.value = _apps.value.map { if (it.id == entry.id) entry else it }
        saveApps()
        updateDerived()
    }

    fun moveApp(fromIndex: Int, toIndex: Int) {
        if (fromIndex == toIndex) return
        if (fromIndex < 0 || toIndex < 0) return
        if (fromIndex >= _apps.value.size || toIndex >= _apps.value.size) return

        val list = _apps.value.toMutableList()
        val item = list.removeAt(fromIndex)
        list.add(toIndex, item)
        _apps.value = list
        saveApps()
        updateDerived()
    }

    fun startDrag(appId: String) {
        // Disable drag when sort/filter/search is active
        if (_sortMode.value != SortMode.MANUAL || _selectedTag.value != null || _searchQuery.value.isNotBlank()) return

        val index = _apps.value.indexOfFirst { it.id == appId }
        if (index >= 0) {
            _dragState.value = DragState(
                draggedId = appId,
                draggedIndex = index,
                currentIndex = index
            )
        }
    }

    fun updateDragPosition(targetIndex: Int) {
        _dragState.value?.let { state ->
            val clampedIndex = targetIndex.coerceIn(0, _apps.value.size - 1)
            _dragState.value = state.copy(currentIndex = clampedIndex)
        }
    }

    fun endDrag() {
        _dragState.value?.let { state ->
            if (state.draggedIndex != state.currentIndex) {
                moveApp(state.draggedIndex, state.currentIndex)
            }
        }
        _dragState.value = null
    }

    fun cancelDrag() {
        _dragState.value = null
    }

    fun getAppIndex(appId: String): Int {
        return _apps.value.indexOfFirst { it.id == appId }
    }

    fun toggleSortMode() {
        _sortMode.value = when (_sortMode.value) {
            SortMode.MANUAL -> SortMode.NAME_ASC
            SortMode.NAME_ASC -> SortMode.NAME_DESC
            SortMode.NAME_DESC -> SortMode.MANUAL
        }
        updateDerived()
    }

    fun toggleViewMode() {
        _viewMode.value = when (_viewMode.value) {
            ViewMode.LIST -> ViewMode.GRID
            ViewMode.GRID -> ViewMode.LIST
        }
        saveSettings()
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
        updateDerived()
    }

    fun setTagFilter(tag: String?) {
        _selectedTag.value = tag
        updateDerived()
    }

    fun renameTag(oldTag: String, newTag: String) {
        if (oldTag == newTag || newTag.isBlank()) return
        _apps.value = _apps.value.map { app ->
            if (app.tags.contains(oldTag)) {
                app.copy(tags = app.tags.map { if (it == oldTag) newTag else it }.distinct())
            } else app
        }
        saveApps()
        updateDerived()
    }

    fun recordLaunch(id: String) {
        _apps.value = _apps.value.map { app ->
            if (app.id == id) app.copy(lastLaunchedAt = System.currentTimeMillis()) else app
        }
        saveApps()
        updateDerived()
    }

    fun deleteTag(tag: String) {
        _apps.value = _apps.value.map { app ->
            if (app.tags.contains(tag)) {
                app.copy(tags = app.tags.filter { it != tag })
            } else app
        }
        if (_selectedTag.value == tag) {
            _selectedTag.value = null
        }
        saveApps()
        updateDerived()
    }
}

data class DragState(
    val draggedId: String,
    val draggedIndex: Int,
    val currentIndex: Int
)
