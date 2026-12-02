package io.vt.framework.ui

import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Article
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.vt.container.GuestLauncher
import io.vt.container.data.GuestRecord
import io.vt.container.data.GuestStore
import io.vt.container.data.InstalledApp
import io.vt.container.data.LaunchOutcome
import io.vt.container.data.ModuleRecord
import io.vt.container.data.ModuleStatusStore
import io.vt.container.data.ModuleStore
import io.vt.container.imports.GuestImporter
import io.vt.container.imports.ModuleImporter
import io.vt.xposed.XposedLog
import io.vt.xposed.XposedRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    VtRoot()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VtRoot() {
    val context = LocalContext.current
    val store = remember { GuestStore.get(context) }
    val moduleStore = remember { ModuleStore.get(context) }
    val importer = remember { GuestImporter(context, store) }
    val moduleImporter = remember { ModuleImporter(context, moduleStore) }
    val launcher = remember { GuestLauncher(context, store) }
    val guests by store.guests.collectAsState()
    val modules by moduleStore.modules.collectAsState()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    var tab by remember { mutableIntStateOf(0) }
    var importOpen by remember { mutableStateOf(false) }
    var installedApps by remember { mutableStateOf<List<InstalledApp>?>(null) }
    var busyText by remember { mutableStateOf<String?>(null) }
    var selectedGuestId by remember { mutableStateOf<String?>(null) }
    var confirmDeleteId by remember { mutableStateOf<String?>(null) }
    var importQuery by rememberSaveable { mutableStateOf("") }
    var moduleImportQuery by rememberSaveable { mutableStateOf("") }
    var moduleImportOpen by remember { mutableStateOf(false) }
    var discoveredModules by remember { mutableStateOf<List<ModuleRecord>>(emptyList()) }
    var moduleGuestIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var runningIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var runningRefresh by remember { mutableIntStateOf(0) }
    var moduleStatuses by remember {
        mutableStateOf<Map<String, Map<String, ModuleStatusStore.Status>>>(emptyMap())
    }

    val openImport: () -> Unit = {
        importQuery = ""
        importOpen = true
    }
    val stopGuest: (GuestRecord) -> Unit = { guest ->
        scope.launch {
            busyText = "停止 ${guest.label}"
            withContext(Dispatchers.IO) { runCatching { launcher.stop(guest) } }
            busyText = null
            runningRefresh++
            snackbar.showSnackbar("已停止 ${guest.label}")
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                busyText = "正在导入 APK"
                val result = importer.importApkFile(uri) { busyText = it }
                busyText = null
                if (result == null) {
                    snackbar.showSnackbar("导入失败，请查看日志")
                } else {
                    snackbar.showSnackbar("已导入 ${result.label}")
                }
            }
        }
    }

    // 模块 Guest（模块自己的配置界面）不进入应用列表，只从「模块」页管理。
    LaunchedEffect(guests) {
        moduleGuestIds = withContext(Dispatchers.IO) {
            guests.filter { ModuleStore.hasXposedEntry(it.baseApk()) }.map { it.id }.toSet()
        }
    }
    val normalGuests = remember(guests, moduleGuestIds) {
        guests.filterNot { it.id in moduleGuestIds }
    }

    val moduleFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                busyText = "正在导入模块"
                val module = moduleImporter.importApk(uri)
                busyText = null
                if (module != null) {
                    moduleImportOpen = false
                    discoveredModules = withContext(Dispatchers.IO) {
                        moduleImporter.discoverInstalled()
                    }
                    snackbar.showSnackbar("模块已导入：${module.label}")
                } else {
                    snackbar.showSnackbar("导入失败，请查看日志")
                }
            }
        }
    }

    LaunchedEffect(importOpen) {
        if (importOpen && installedApps == null) {
            installedApps = withContext(Dispatchers.IO) { importer.listInstalledApps() }
        }
    }

    LaunchedEffect(tab) {
        if (tab == 1) {
            discoveredModules = withContext(Dispatchers.IO) { moduleImporter.discoverInstalled() }
        }
    }

    // 运行状态与模块加载状态在 IO 线程批量刷新，避免卡片组合时读文件/扫 /proc。
    val guestIdsKey = guests.joinToString("|") { it.id }
    LaunchedEffect(tab, guestIdsKey, runningRefresh) {
        if (tab != 0) {
            runningIds = emptySet()
            return@LaunchedEffect
        }
        while (true) {
            val snapshot = guests
            val result = withContext(Dispatchers.IO) {
                val running = runCatching { launcher.runningGuestIds(snapshot) }
                    .getOrDefault(emptySet())
                val statuses = snapshot.associate { guest ->
                    guest.id to runCatching {
                        ModuleStatusStore.read(context, guest.sourcePackage)
                    }.getOrDefault(emptyMap())
                }
                running to statuses
            }
            runningIds = result.first
            moduleStatuses = result.second
            delay(4000)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        when (tab) {
                            0 -> "VT 框架"
                            1 -> "Xposed 模块"
                            2 -> "运行日志"
                            else -> "设置"
                        }
                    )
                },
                actions = {
                    if (tab == 0) {
                        IconButton(onClick = openImport) {
                            Icon(Icons.Filled.Add, contentDescription = "导入应用")
                        }
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(Icons.Filled.Apps, contentDescription = "应用") },
                    label = { Text("应用") }
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Icon(Icons.Filled.Extension, contentDescription = "模块") },
                    label = { Text("模块") }
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    icon = { Icon(Icons.Filled.Article, contentDescription = "日志") },
                    label = { Text("日志") }
                )
                NavigationBarItem(
                    selected = tab == 3,
                    onClick = { tab = 3 },
                    icon = { Icon(Icons.Filled.Settings, contentDescription = "设置") },
                    label = { Text("设置") }
                )
            }
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (tab) {
                0 -> AppsScreen(
                    guests = normalGuests,
                    runningIds = runningIds,
                    moduleStatuses = moduleStatuses,
                    onLaunch = { guest ->
                        scope.launch {
                            busyText = "启动 ${guest.label}"
                            if (guest.autoUpdate) {
                                runCatching { importer.updateFromDevice(guest) }
                            }
                            busyText = null
                            when (val outcome = launcher.launch(guest)) {
                                is LaunchOutcome.Success -> runningRefresh++
                                is LaunchOutcome.Failure -> snackbar.showSnackbar(outcome.message)
                            }
                        }
                    },
                    onStop = stopGuest,
                    onOpen = { selectedGuestId = it.id },
                    onRefresh = { runningRefresh++ },
                    onImport = openImport
                )
                1 -> ModulesScreen(
                    modules = modules,
                    discoveredCount = discoveredModules.size,
                    containerGuests = guests.filter { it.id in moduleGuestIds }
                        .associateBy { it.sourcePackage },
                    runningIds = runningIds,
                    enabledCounts = modules.associate { module ->
                        module.packageName to guests.count {
                            it.enabledModules.contains(module.packageName)
                        }
                    },
                    busy = busyText,
                    onRefresh = {
                        scope.launch {
                            busyText = "扫描模块"
                            discoveredModules = withContext(Dispatchers.IO) {
                                moduleImporter.discoverInstalled()
                            }
                            busyText = null
                        }
                    },
                    onImport = {
                        moduleImportQuery = ""
                        moduleImportOpen = true
                        scope.launch {
                            discoveredModules = withContext(Dispatchers.IO) {
                                moduleImporter.discoverInstalled()
                            }
                        }
                    },
                    onPickApk = {
                        moduleFilePicker.launch(
                            arrayOf("application/vnd.android.package-archive", "*/*")
                        )
                    },
                    onOpenModuleInContainer = { module ->
                        scope.launch {
                            busyText = "准备容器内界面"
                            try {
                                var guest = store.findBySourcePackage(module.packageName)
                                if (guest == null) {
                                    guest = importer.importInstalled(module.packageName) { busyText = it }
                                }
                                if (guest == null) {
                                    snackbar.showSnackbar("${module.label} 没有可启动的界面")
                                } else {
                                    when (val outcome = launcher.launch(guest)) {
                                        is LaunchOutcome.Success -> runningRefresh++
                                        is LaunchOutcome.Failure -> snackbar.showSnackbar(outcome.message)
                                    }
                                }
                            } finally {
                                busyText = null
                            }
                        }
                    }
                )
                2 -> LogsScreen()
                else -> SettingsScreen(
                    guestsCount = normalGuests.size,
                    modulesCount = modules.size
                )
            }
            busyText?.let {
                Surface(
                    modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant
                ) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(it)
                    }
                }
            }
        }
    }

    if (importOpen) {
        val apps = installedApps
        val filteredApps = remember(apps, importQuery) {
            apps?.filter {
                !it.isXposedModule &&
                    (importQuery.isBlank() ||
                        it.label.contains(importQuery, ignoreCase = true) ||
                        it.packageName.contains(importQuery, ignoreCase = true))
            }
        }
        AlertDialog(
            onDismissRequest = { importOpen = false },
            title = { Text("把应用导入 VT") },
            text = {
                Column {
                    Text("选择已安装应用；导入后会复制 APK 与原生库，原应用不受影响。列表已隐藏系统应用、游戏和 Xposed 模块；模块请在「模块」页导入。")
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = importQuery,
                        onValueChange = { importQuery = it },
                        placeholder = { Text("搜索应用或包名") },
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                        trailingIcon = {
                            if (importQuery.isNotEmpty()) {
                                IconButton(onClick = { importQuery = "" }) {
                                    Icon(Icons.Filled.Close, contentDescription = "清除搜索")
                                }
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    if (apps == null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text("正在读取应用列表")
                        }
                    } else if (filteredApps.isNullOrEmpty()) {
                        Text(
                            if (importQuery.isBlank()) "没有可导入的应用" else "没有匹配的应用",
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                            items(filteredApps, key = { it.packageName }) { app ->
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(app.label, fontWeight = FontWeight.Medium)
                                        Text(
                                            "${app.packageName}  ${app.versionName}",
                                            fontSize = 12.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        if (app.isXposedModule) {
                                            Text("Xposed 模块", fontSize = 11.sp)
                                        }
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Button(onClick = {
                                        scope.launch {
                                            busyText = "正在导入 ${app.label}"
                                            val record = importer.importInstalled(app.packageName) { busyText = it }
                                            busyText = null
                                            if (record == null) {
                                                snackbar.showSnackbar("导入失败，请查看日志")
                                            } else {
                                                importOpen = false
                                                snackbar.showSnackbar("已导入 ${record.label}，可在详情中勾选 Xposed 模块")
                                            }
                                        }
                                    }) { Text("导入") }
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { filePicker.launch(arrayOf("application/vnd.android.package-archive", "*/*")) }) {
                    Text("从 APK 文件导入")
                }
            },
            dismissButton = { TextButton(onClick = { importOpen = false }) { Text("关闭") } }
        )
    }

    if (moduleImportOpen) {
        val candidates = discoveredModules.filter {
            moduleImportQuery.isBlank() ||
                it.label.contains(moduleImportQuery, ignoreCase = true) ||
                it.packageName.contains(moduleImportQuery, ignoreCase = true)
        }
        AlertDialog(
            onDismissRequest = { moduleImportOpen = false },
            title = { Text("导入 Xposed 模块") },
            text = {
                Column {
                    Text("模块需要先导入容器才能启用；导入会复制模块 APK，原应用不受影响。")
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = moduleImportQuery,
                        onValueChange = { moduleImportQuery = it },
                        placeholder = { Text("搜索模块或包名") },
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                        trailingIcon = {
                            if (moduleImportQuery.isNotEmpty()) {
                                IconButton(onClick = { moduleImportQuery = "" }) {
                                    Icon(Icons.Filled.Close, contentDescription = "清除搜索")
                                }
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    if (candidates.isEmpty()) {
                        Text(
                            "没有发现未导入的 Xposed 模块。",
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                            items(candidates, key = { it.packageName }) { module ->
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(module.label, fontWeight = FontWeight.Medium)
                                        Text(
                                            "${module.packageName}  ${module.versionName}",
                                            fontSize = 12.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Button(onClick = {
                                        scope.launch {
                                            busyText = "导入 ${module.label}"
                                            val record = moduleImporter.importInstalled(module.packageName)
                                            busyText = null
                                            if (record == null) {
                                                snackbar.showSnackbar("导入失败，请查看日志")
                                            } else {
                                                discoveredModules = withContext(Dispatchers.IO) {
                                                    moduleImporter.discoverInstalled()
                                                }
                                                snackbar.showSnackbar(
                                                    "已导入 ${record.label}，可在应用详情中勾选"
                                                )
                                            }
                                        }
                                    }) { Text("导入") }
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    moduleFilePicker.launch(
                        arrayOf("application/vnd.android.package-archive", "*/*")
                    )
                }) { Text("从 APK 文件导入") }
            },
            dismissButton = {
                TextButton(onClick = { moduleImportOpen = false }) { Text("关闭") }
            }
        )
    }

    val selected = guests.firstOrNull { it.id == selectedGuestId }
    if (selected != null) {
        val liveModules = modules
        GuestDetailDialog(
            guest = selected,
            modules = liveModules,
            running = runningIds.contains(selected.id),
            moduleStatuses = moduleStatuses[selected.id].orEmpty(),
            onDismiss = { selectedGuestId = null },
            onToggleModule = { pkg, enabled ->
                val updated = selected.enabledModules.toMutableSet()
                if (enabled) updated.add(pkg) else updated.remove(pkg)
                store.setEnabledModules(selected.id, updated)
            },
            onToggleAutoUpdate = { store.setAutoUpdate(selected.id, it) },
            onLaunch = {
                scope.launch {
                    busyText = "启动 ${selected.label}"
                    if (selected.autoUpdate) runCatching { importer.updateFromDevice(selected) }
                    busyText = null
                    when (val outcome = launcher.launch(selected)) {
                        is LaunchOutcome.Success -> runningRefresh++
                        is LaunchOutcome.Failure -> snackbar.showSnackbar(outcome.message)
                    }
                }
            },
            onClearCache = {
                scope.launch {
                    busyText = "清除缓存"
                    val stillRunning = withContext(Dispatchers.IO) {
                        runCatching { launcher.runningGuestIds(listOf(selected)) }
                            .getOrDefault(emptySet())
                            .isNotEmpty()
                    }
                    if (stillRunning) {
                        busyText = null
                        snackbar.showSnackbar("请先停止 ${selected.label} 再清除缓存")
                        return@launch
                    }
                    withContext(Dispatchers.IO) {
                        File(selected.dataDir, "cache").deleteRecursively()
                        File(selected.dataDir, "code_cache").deleteRecursively()
                        selected.deviceProtectedDataDir.takeIf { it.isNotBlank() }?.let {
                            File(it, "cache").deleteRecursively()
                        }
                    }
                    busyText = null
                    snackbar.showSnackbar("已清除 ${selected.label} 的缓存")
                }
            },
            onCheckUpdate = {
                scope.launch {
                    busyText = "检查更新"
                    val status = importer.checkUpdate(selected)
                    busyText = null
                    snackbar.showSnackbar(status.message)
                    if (status.updateAvailable) {
                        val updated = importer.updateFromDevice(selected)
                        if (updated != null) {
                            snackbar.showSnackbar("已更新到 ${updated.versionName}，数据与模块选择已保留")
                        }
                    }
                }
            },
            onClearData = {
                scope.launch {
                    busyText = "清除 ${selected.label} 的数据"
                    withContext(Dispatchers.IO) {
                        runCatching { launcher.stop(selected) }
                        delay(600)
                        File(selected.dataDir).deleteRecursively()
                        selected.deviceProtectedDataDir.takeIf { it.isNotBlank() }?.let {
                            File(it).deleteRecursively()
                            File(it).mkdirs()
                        }
                        store.ensureGuestLayout(selected)
                    }
                    busyText = null
                    runningRefresh++
                    snackbar.showSnackbar("已清除 ${selected.label} 的容器数据")
                }
            },
            onStop = { stopGuest(selected) },
            onDelete = { confirmDeleteId = selected.id }
        )
    }

    if (confirmDeleteId != null) {
        AlertDialog(
            onDismissRequest = { confirmDeleteId = null },
            title = { Text("删除导入的应用？") },
            text = { Text("将删除容器内的 APK、原生库和全部数据，真机原应用不受影响。请先确认该应用未在运行。") },
            confirmButton = {
                TextButton(onClick = {
                    val id = confirmDeleteId
                    confirmDeleteId = null
                    selectedGuestId = null
                    if (id != null) {
                        store.getById(id)?.let { launcher.stop(it) }
                        scope.launch(Dispatchers.IO) {
                            kotlinx.coroutines.delay(500)
                            store.getById(id)?.let { File(store.guestRoot(it).absolutePath).deleteRecursively() }
                            store.remove(id)
                        }
                    }
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteId = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun AppsScreen(
    guests: List<GuestRecord>,
    runningIds: Set<String>,
    moduleStatuses: Map<String, Map<String, ModuleStatusStore.Status>>,
    onLaunch: (GuestRecord) -> Unit,
    onStop: (GuestRecord) -> Unit,
    onOpen: (GuestRecord) -> Unit,
    onRefresh: () -> Unit,
    onImport: () -> Unit
) {
    var query by rememberSaveable { mutableStateOf("") }
    if (guests.isEmpty()) {
        Column(
            Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("还没有导入应用", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(8.dp))
            Text("点击右上角 + 导入，然后在应用详情中勾选 Xposed 模块。")
            Spacer(Modifier.height(20.dp))
            Button(onClick = onImport) { Text("导入应用") }
        }
        return
    }
    val filtered = remember(guests, query) {
        if (query.isBlank()) {
            guests
        } else {
            guests.filter {
                it.label.contains(query, ignoreCase = true) ||
                    it.sourcePackage.contains(query, ignoreCase = true)
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜索应用或包名") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Filled.Close, contentDescription = "清除搜索")
                        }
                    }
                },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onRefresh) {
                Icon(Icons.Filled.Refresh, contentDescription = "刷新运行状态")
            }
        }
        if (filtered.isEmpty()) {
            Column(
                Modifier.fillMaxSize().padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("没有匹配的应用", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text("试试应用名或包名的一部分。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                TextButton(onClick = { query = "" }) { Text("清除搜索") }
            }
        } else {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(filtered, key = { it.id }) { guest ->
                    GuestCard(
                        guest = guest,
                        statuses = moduleStatuses[guest.id].orEmpty(),
                        running = runningIds.contains(guest.id),
                        onLaunch = onLaunch,
                        onStop = onStop,
                        onOpen = onOpen
                    )
                }
            }
        }
    }
}

@Composable
private fun GuestCard(
    guest: GuestRecord,
    statuses: Map<String, ModuleStatusStore.Status>,
    running: Boolean,
    onLaunch: (GuestRecord) -> Unit,
    onStop: (GuestRecord) -> Unit,
    onOpen: (GuestRecord) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        onClick = { onOpen(guest) }
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            GuestIcon(guest)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        guest.label,
                        modifier = Modifier.weight(1f),
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 17.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (running) {
                        Spacer(Modifier.width(6.dp))
                        RunningBadge()
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    guest.sourcePackage,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                val version = guest.versionName.ifBlank { guest.versionCode.toString() }
                Text(
                    "v$version · ${guest.activities.size} Activity",
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(4.dp))
                ModuleStatusLine(guest, statuses)
            }
            Spacer(Modifier.width(8.dp))
            if (running) {
                OutlinedButton(
                    onClick = { onStop(guest) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) { Text("停止") }
            } else {
                Button(
                    onClick = { onLaunch(guest) },
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
                ) { Text("启动") }
            }
        }
    }
}

@Composable
private fun RunningBadge() {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
        Text(
            "运行中",
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onPrimaryContainer
        )
    }
}

@Composable
private fun ModuleStatusLine(
    guest: GuestRecord,
    statuses: Map<String, ModuleStatusStore.Status>
) {
    if (guest.enabledModules.isEmpty()) {
        Text("未启用模块", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val enabledStatuses = guest.enabledModules.mapNotNull { statuses[it] }
    val failures = enabledStatuses.count { !it.ok }
    val loaded = enabledStatuses.count { it.ok }
    val (text, color) = when {
        failures > 0 -> "$failures 个模块加载失败" to MaterialTheme.colorScheme.error
        loaded > 0 -> "$loaded 个模块已加载" to MaterialTheme.colorScheme.primary
        else -> "模块待首次启动" to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Text(
        "● $text",
        fontSize = 11.sp,
        color = color,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}

@Composable
private fun GuestIcon(guest: GuestRecord) {
    val bitmap = remember(guest.iconPath) {
        guest.iconPath?.let { BitmapFactory.decodeFile(it) }
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = guest.label,
            modifier = Modifier.size(48.dp),
            contentScale = ContentScale.Fit
        )
    } else {
        Box(
            Modifier.size(48.dp),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Filled.Android,
                contentDescription = guest.label,
                modifier = Modifier.size(36.dp)
            )
        }
    }
}

@Composable
private fun ModulesScreen(
    modules: List<ModuleRecord>,
    discoveredCount: Int,
    containerGuests: Map<String, GuestRecord>,
    runningIds: Set<String>,
    enabledCounts: Map<String, Int>,
    busy: String?,
    onRefresh: () -> Unit,
    onImport: () -> Unit,
    onPickApk: () -> Unit,
    onOpenModuleInContainer: (ModuleRecord) -> Unit
) {
    val context = LocalContext.current
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("已导入 ${modules.size} 个 Xposed 模块")
                if (discoveredCount > 0) {
                    Text(
                        "发现 $discoveredCount 个未导入模块",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            IconButton(onClick = onRefresh) {
                Icon(Icons.Filled.Refresh, contentDescription = "扫描未导入模块")
            }
            IconButton(onClick = onImport) {
                Icon(Icons.Filled.Add, contentDescription = "导入模块")
            }
        }
        if (modules.isNotEmpty()) {
            Text(
                "模块配置只在容器内运行；真机模块设置不会带入容器。",
                modifier = Modifier.padding(horizontal = 16.dp),
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
        }
        if (modules.isEmpty()) {
            Column(Modifier.padding(24.dp)) {
                Text("尚未导入 Xposed 模块", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text("模块需要像应用一样先导入容器，之后才会被加载和启用；导入会复制模块 APK，原应用不受影响。")
                if (discoveredCount > 0) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "已发现 $discoveredCount 个可导入模块。",
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(Modifier.height(12.dp))
                Button(onClick = onImport) { Text("导入模块") }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = onPickApk) { Text("从 APK 文件导入") }
            }
        } else {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
                items(modules, key = { it.packageName }) { module ->
                    Card(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
                        Column(Modifier.padding(14.dp)) {
                            Text(module.label, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${module.packageName} · ${module.versionName}",
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val api = when {
                                module.minApi > 0 && module.minApi == module.targetApi ->
                                    "API ${module.minApi}"
                                module.minApi > 0 || module.targetApi > 0 ->
                                    "API ${module.minApi}-${module.targetApi}"
                                else -> "API -"
                            }
                            val kind = if (module.libxposed) "libxposed" else "legacy"
                            val scopeText = if (module.scope.isEmpty()) {
                                "作用域未声明"
                            } else {
                                "作用域: " + module.scope.take(2).joinToString(", ") +
                                    if (module.scope.size > 2) " 等${module.scope.size}个" else ""
                            }
                            Text(
                                "$api · $kind · $scopeText",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            val enabled = enabledCounts[module.packageName] ?: 0
                            if (enabled > 0) {
                                Text(
                                    "已启用 $enabled 个应用",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (module.description.isNotBlank()) {
                                Spacer(Modifier.height(6.dp))
                                Text(module.description, fontSize = 13.sp)
                            }
                            val containerGuest = containerGuests[module.packageName]
                            if (containerGuest != null) {
                                val running = runningIds.contains(containerGuest.id)
                                Text(
                                    "容器配置已导入" + if (running) " · 运行中" else "",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            } else {
                                Text(
                                    "容器配置未导入",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            val launchIntent = remember(module.packageName) {
                                runCatching {
                                    context.packageManager
                                        .getLaunchIntentForPackage(module.packageName)
                                }.getOrNull()
                            }
                            if (containerGuest != null || launchIntent != null) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    TextButton(onClick = { onOpenModuleInContainer(module) }) {
                                        Text(if (containerGuest != null) "打开容器界面" else "容器内界面")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (busy != null) {
            Text(busy, modifier = Modifier.padding(16.dp))
        }
    }
}

@Composable
private fun LogsScreen() {
    val context = LocalContext.current
    var content by remember { mutableStateOf("") }
    var refreshToken by remember { mutableIntStateOf(0) }

    LaunchedEffect(refreshToken) {
        content = withContext(Dispatchers.IO) {
            val file = File(File(context.filesDir, "logs"), "xposed.log")
            if (file.isFile) file.readLines().takeLast(400).joinToString("\n") else "暂无日志"
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("容器与模块日志", modifier = Modifier.weight(1f))
            IconButton(onClick = { refreshToken++ }) { Icon(Icons.Filled.Refresh, contentDescription = "刷新") }
            TextButton(onClick = {
                File(File(context.filesDir, "logs"), "xposed.log").delete()
                refreshToken++
            }) { Text("清空") }
        }
        SelectionContainer(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
            Text(
                text = content,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                modifier = Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)
            )
        }
    }
}

@Composable
private fun SettingsScreen(guestsCount: Int, modulesCount: Int) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        Text("VT 框架 0.1.0", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(4.dp))
        Text("免 root、免改包的 Xposed 容器", color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(20.dp))

        SettingsRow("Android 版本", "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        SettingsRow("支持范围", "Android 9–16（minSdk 28；已在 Android 15/16 验证）")
        SettingsRow("容器进程", "4 个槽位（:g0–:g3），每槽一个 Guest 进程")
        SettingsRow("ABI", Build.SUPPORTED_ABIS.joinToString(", "))
        SettingsRow(
            "Hook 引擎",
            if (XposedRuntime.isReady()) {
                "LSPlant + Xposed API 82 + libxposed 101/102"
            } else {
                "LSPlant 未初始化"
            }
        )
        SettingsRow("已导入应用", guestsCount.toString())
        SettingsRow("已识别模块", modulesCount.toString())
        Spacer(Modifier.height(20.dp))

        Text("使用方式", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text("1. 在「应用」页导入真机已安装应用（复制 APK / split / 原生库，不改原包）。")
        Text("2. 在「模块」页导入已安装模块或模块 APK；未导入的模块不会加载。")
        Text("3. 在应用详情中勾选已导入的 Xposed 模块。")
        Text("4. 点启动；应用在独立 :g0–:g3 进程内运行，模块只作用于该容器进程。")
        Text("5. 真机应用/模块更新后，重新导入即可更新容器副本，容器数据保留。")
        Spacer(Modifier.height(16.dp))
        Text("已知限制", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text("• 模块设置页的 SharedPreferences 在容器内独立保存，并自动镜像到 files/module_prefs；宿主机模块数据不会被读取。")
        Text("• 模块设置页的 /sdcard 映射到容器沙箱；宿主机文件与媒体不向其开放。")
        Text("• 资源替换（IXposedHookInitPackageResources）仅提供字符串级有限支持。")
        Text("• libxposed 热重载与 system_server/系统进程注入尚未支持。")
        Text("• 模块写 Android/media|data/<guest> 时会重定向到 guest 数据目录。")
        Text("• 多进程应用的非主进程、ContentProvider/Service 与签名级反容器检测仍在完善。")
        Spacer(Modifier.height(16.dp))
        SettingsRow("日志文件", "App files/logs/xposed.log")
    }
}

@Composable
private fun SettingsRow(title: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(title, modifier = Modifier.width(110.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, modifier = Modifier.weight(1f))
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var index = -1
    while (value >= 1024 && index < units.lastIndex) {
        value /= 1024
        index++
    }
    return String.format(java.util.Locale.US, "%.1f %s", value, units[index])
}

@Composable
private fun GuestDetailDialog(
    guest: GuestRecord,
    modules: List<ModuleRecord>,
    running: Boolean,
    moduleStatuses: Map<String, ModuleStatusStore.Status>,
    onDismiss: () -> Unit,
    onToggleModule: (String, Boolean) -> Unit,
    onToggleAutoUpdate: (Boolean) -> Unit,
    onLaunch: () -> Unit,
    onCheckUpdate: () -> Unit,
    onClearCache: () -> Unit,
    onClearData: () -> Unit,
    onStop: () -> Unit,
    onDelete: () -> Unit
) {
    val dataSize by produceState<Long?>(null, guest.id) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                File(guest.dataDir).walkTopDown().filter { it.isFile }.sumOf { it.length() }
            }.getOrDefault(0L)
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(guest.label) },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                Text(guest.sourcePackage, fontSize = 12.sp)
                val version = guest.versionName.ifBlank { guest.versionCode.toString() }
                Text(
                    "版本 $version · ${guest.activities.size} 个 Activity · " +
                        "数据 ${dataSize?.let { formatBytes(it) } ?: "计算中…"}"
                )
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("随真机更新", modifier = Modifier.weight(1f))
                    Switch(checked = guest.autoUpdate, onCheckedChange = onToggleAutoUpdate)
                }
                Spacer(Modifier.height(8.dp))
                Text("Xposed 模块（仅对当前应用生效）", fontWeight = FontWeight.SemiBold)
                if (modules.isEmpty()) {
                    Text("没有可用模块，请先在「模块」页刷新或安装模块。", fontSize = 13.sp)
                } else {
                    modules.sortedByDescending {
                        it.scope.isEmpty() || it.scope.contains(guest.sourcePackage)
                    }.forEach { module ->
                        val scoped = module.scope.isEmpty() ||
                            module.scope.contains(guest.sourcePackage)
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(module.label, fontSize = 14.sp)
                                Text(module.packageName, fontSize = 11.sp)
                                if (!scoped) {
                                    Text(
                                        "作用域不含此应用",
                                        fontSize = 10.sp,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                }
                                moduleStatuses[module.packageName]?.let { status ->
                                    val time = remember(status.time) {
                                        java.text.SimpleDateFormat(
                                            "HH:mm", java.util.Locale.getDefault()
                                        ).format(java.util.Date(status.time))
                                    }
                                    Text(
                                        if (status.ok) {
                                            "上次加载成功 · $time"
                                        } else {
                                            "上次加载失败 · $time: ${status.message.take(80)}"
                                        },
                                        fontSize = 10.sp,
                                        color = if (status.ok) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.error
                                        }
                                    )
                                }
                            }
                            Switch(
                                checked = guest.enabledModules.contains(module.packageName),
                                onCheckedChange = { onToggleModule(module.packageName, it) }
                            )
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onLaunch, modifier = Modifier.weight(1f)) { Text("启动") }
                    OutlinedButton(
                        onClick = onStop,
                        modifier = Modifier.weight(1f),
                        enabled = running
                    ) { Text("停止") }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onCheckUpdate, modifier = Modifier.weight(1f)) { Text("检查更新") }
                    OutlinedButton(onClick = onClearCache, modifier = Modifier.weight(1f)) { Text("清除缓存") }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onClearData, modifier = Modifier.weight(1f)) { Text("清除数据") }
                    OutlinedButton(onClick = onDelete, modifier = Modifier.weight(1f)) { Text("删除导入") }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "提示：首次启动某应用时，模块会在启动 Activity 实例化与 guest Application 创建之前加载。",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}
