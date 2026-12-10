package com.classflow.timetable.ui.screen.settings

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.res.painterResource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.classflow.timetable.ui.icon.CustomIconPin
import com.classflow.timetable.ui.icon.LauncherIcon
import com.classflow.timetable.ui.icon.LauncherIconManager
import com.classflow.timetable.ui.navigation.hint
import com.classflow.timetable.ui.navigation.icon
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.classflow.timetable.BuildConfig
import com.classflow.timetable.core.time.AppClock
import com.classflow.timetable.domain.model.AppSettings
import com.classflow.timetable.domain.model.Semester
import com.classflow.timetable.domain.model.BackdropStrength
import com.classflow.timetable.domain.model.NavTab
import com.classflow.timetable.domain.model.ThemeMode
import com.classflow.timetable.domain.repository.SettingsRepository
import com.classflow.timetable.domain.repository.TimetableRepository
import com.classflow.timetable.domain.usecase.AutoSyncUseCase
import com.classflow.timetable.domain.usecase.WeekResolver
import com.classflow.timetable.data.local.BackdropStore
import com.classflow.timetable.reminder.NotificationHelper
import com.classflow.timetable.reminder.ReminderScheduler
import com.classflow.timetable.ui.theme.GlassCard
import com.classflow.timetable.ui.theme.GlassPalette
import com.classflow.timetable.ui.theme.LiquidBackdrop
import com.classflow.timetable.ui.theme.LocalGlassPalette
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    timetableRepository: TimetableRepository,
    private val clock: AppClock,
    private val accountStore: com.classflow.timetable.data.local.SztuAccountStore,
    pomodoroEngine: com.classflow.timetable.pomodoro.PomodoroEngine,
    private val autoSync: com.classflow.timetable.sync.AutoSyncBootstrap,
    private val keepAlive: com.classflow.timetable.domain.usecase.SztuKeepAlive,
    private val autoSyncUseCase: com.classflow.timetable.domain.usecase.AutoSyncUseCase,
    @ApplicationContext private val context: android.content.Context,
) : ViewModel() {

    /** 番茄钟的时长显示在设置页那一行里，所以要跟着引擎的实时值走。 */
    val pomodoro: StateFlow<com.classflow.timetable.pomodoro.PomodoroUiState> = pomodoroEngine.state

    val settings: StateFlow<AppSettings> = settingsRepository.settings.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        AppSettings(),
    )

    val semester: StateFlow<Semester?> = timetableRepository.observeActiveSemester()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * 教务系统是否同步过。
     * 注意不能拿「有没有学期」来判断——首次启动就有一个默认学期，
     * 那样一进设置页就显示"已连接"，是假的。这里只认真正登录同步成功后写下的学期名。
     */
    val sztuSemesterName: StateFlow<String> = accountStore.semesterName
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")

    /** 上次自动同步的时间（0 表示从没跑过）。 */
    val lastAutoSyncAt: StateFlow<Long> = accountStore.autoSyncAt
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0L)

    /** 「立即检查更新」的过程状态：用户点下去之后必须有回应。 */
    sealed interface SyncUiState {
        object Idle : SyncUiState
        object Running : SyncUiState
        data class Ok(val text: String) : SyncUiState
        data class NeedLogin(val text: String) : SyncUiState
        data class Error(val text: String) : SyncUiState
    }

    private val _syncState = MutableStateFlow<SyncUiState>(SyncUiState.Idle)
    val syncState: StateFlow<SyncUiState> = _syncState.asStateFlow()

    /** 情侣课表：导过谁的课表，用来在设置里显示状态。 */
    val partnerUsername: StateFlow<String> = accountStore.partnerUsername
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")

    /** 清掉学校的会话 Cookie / 学期记录；下次进同步页要重新走一遍学校登录页。 */
    fun forgetSztuLogin() {
        viewModelScope.launch { accountStore.forgetEverything() }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { settingsRepository.setThemeMode(mode) }
    }

    fun setReminderEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setReminderEnabled(enabled)
            if (enabled) ReminderScheduler.rescheduleAll(context) else ReminderScheduler.cancelAll(context)
        }
    }

    fun setReminderMinutes(minutes: Int) {
        viewModelScope.launch {
            settingsRepository.setReminderMinutes(minutes)
            ReminderScheduler.rescheduleAll(context)
        }
    }

    /** 把用户选的图存进私有目录再写设置：content:// 的授权活不过这次进程。 */
    fun setBackdrop(uri: android.net.Uri) {
        viewModelScope.launch {
            if (BackdropStore.save(context, uri)) {
                settingsRepository.setBackdropFile(BackdropStore.FILE_NAME)
            }
        }
    }

    fun clearBackdrop() {
        viewModelScope.launch {
            BackdropStore.clear(context)
            settingsRepository.setBackdropFile(null)
        }
    }

    fun setBackdropStrength(strength: BackdropStrength) {
        viewModelScope.launch { settingsRepository.setBackdropStrength(strength) }
    }

    fun setHomeTab(tab: NavTab) {
        viewModelScope.launch { settingsRepository.setHomeTab(tab) }
    }

    fun setBottomTabVisible(tab: NavTab, visible: Boolean) {
        viewModelScope.launch { settingsRepository.setBottomTabVisible(tab, visible) }
    }

    /** 「保持登录」：后台心跳 + 开到最大时立刻探一次，让用户马上知道有没有用。 */
    fun setKeepAliveEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setKeepAliveEnabled(enabled)
            com.classflow.timetable.sync.SessionKeepAliveScheduler.sync(context, enabled)
            if (enabled) runCatching { keepAlive.run() }
        }
    }

    fun setAutoSyncEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.setAutoSyncEnabled(enabled)
            // 刚打开时如果这周还没同步过，立刻补一次；关掉只影响下一次触发，
            // 已经排进队列的那次不必去打扰它
            if (enabled) autoSync.start(context)
        }
    }

    /**
     * 设置页的「立即检查更新」。
     *
     * 以前这里是丢一个 WorkManager 任务就返回：用户点完屏幕上什么都不发生，
     * 网络慢、会话过期、开关关着，全都长得一样 —— 只能说是"失败了"。
     * 现在直接在当前页面跑，跑完把结果写出来：改了什么 / 为什么没成 / 要不要去登录。
     */
    fun syncNow() {
        if (_syncState.value is SyncUiState.Running) return
        _syncState.value = SyncUiState.Running
        viewModelScope.launch {
            _syncState.value = when (val result = autoSyncUseCase(manual = true)) {
                AutoSyncUseCase.Result.Skipped ->
                    SyncUiState.Ok("已是最新，和教务一致。")

                is AutoSyncUseCase.Result.NeedsLogin -> SyncUiState.NeedLogin(result.message)

                AutoSyncUseCase.Result.Empty ->
                    SyncUiState.Error("教务这次返回的是空课表，已跳过，没动你的课表。")

                is AutoSyncUseCase.Result.Updated -> SyncUiState.Ok(summarize(result))

                is AutoSyncUseCase.Result.Failed -> SyncUiState.Error(result.message)
            }
        }
    }

    private fun summarize(result: AutoSyncUseCase.Result.Updated): String {
        val o = result.outcome
        val parts = buildList {
            if (o.insertedCourses > 0) add("新增 ${o.insertedCourses} 门课")
            if (o.updatedCourses > 0) add("更新 ${o.updatedCourses} 门")
            if (o.repairedSessions > 0) add("补上 ${o.repairedSessions} 个教室")
            if (o.removedSessions > 0) add("改掉 ${o.removedSessions} 个时段")
        }
        return if (parts.isEmpty()) "已是最新，和教务一致。" else parts.joinToString("，")
    }

    /** 桌面图标：alias 的启用状态存在 PackageManager 里，不在 DataStore，所以要现查一遍。 */
    private val _launcherIcon = MutableStateFlow(LauncherIconManager.current(context))
    val launcherIcon: StateFlow<LauncherIcon> = _launcherIcon.asStateFlow()

    fun setLauncherIcon(icon: LauncherIcon) {
        if (LauncherIconManager.apply(context, icon)) {
            _launcherIcon.value = icon
        }
    }

    /** 自定义图标走桌面快捷方式：Android 不允许运行时替换应用图标本身。 */
    fun pinCustomIcon(uri: android.net.Uri) {
        viewModelScope.launch { CustomIconPin.pin(context, uri) }
    }

    fun hasNotificationPermission(): Boolean = NotificationHelper.hasPermission(context)

    fun currentWeekLabel(semester: Semester?): String {
        if (semester == null) return "未设置"
        val state = WeekResolver.resolve(semester, clock.today())
        return "第 ${state.week} 周" + if (state.isOverridden) "（手动）" else ""
    }
}

private val REMINDER_MINUTE_OPTIONS = listOf(5, 10, 15, 20, 30)

@Composable
fun SettingsScreen(
    onOpenSemester: () -> Unit,
    onOpenSlots: () -> Unit,
    onOpenImport: () -> Unit,
    onOpenSztu: () -> Unit,
    onOpenGrades: () -> Unit,
    onOpenExams: () -> Unit,
    onOpenLuck: () -> Unit,
    onOpenNbw: () -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenBackup: () -> Unit,
    onOpenWidgetGuide: () -> Unit,
    onOpenPrivacy: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenPomodoro: () -> Unit,
    /** 页面入口：点「页面与底部栏」里任意一行都能打开对应页面。 */
    onOpenTab: (NavTab) -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val semester by viewModel.semester.collectAsStateWithLifecycle()
    val sztuSemester by viewModel.sztuSemesterName.collectAsStateWithLifecycle()
    val pomodoro by viewModel.pomodoro.collectAsStateWithLifecycle()
    val lastAutoSync by viewModel.lastAutoSyncAt.collectAsStateWithLifecycle()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    val palette = LocalGlassPalette.current
    var permissionHint by remember { mutableStateOf(false) }

    val hasBackdrop = settings.backdropFile != null
    val backdropPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri -> if (uri != null) viewModel.setBackdrop(uri) }

    val launcherIcon by viewModel.launcherIcon.collectAsStateWithLifecycle()
    val iconPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri -> if (uri != null) viewModel.pinCustomIcon(uri) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.setReminderEnabled(granted)
        permissionHint = !granted
    }

    fun toggleReminder(enabled: Boolean) {
        if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !viewModel.hasNotificationPermission()
        ) {
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            viewModel.setReminderEnabled(enabled)
            permissionHint = enabled && !viewModel.hasNotificationPermission()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .statusBarsPadding()
            .padding(horizontal = 18.dp)
            .padding(top = 12.dp, bottom = 120.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.Settings,
                    contentDescription = null,
                    tint = palette.textSecondary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "设置",
                    color = palette.textPrimary,
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold,
                )
            }

            SyncHeroCard(palette = palette, sztuSemester = sztuSemester, onClick = onOpenSztu)

            if (sztuSemester.isNotBlank()) {
                Text(
                    "忘记学校登录（清掉本机保存的会话）",
                    color = palette.danger,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = viewModel::forgetSztuLogin)
                        .padding(start = 6.dp, top = 2.dp, bottom = 2.dp),
                )
            }

            GlassSection(palette, "自动更新") {
                AutoSyncSwitchRow(
                    palette = palette,
                    enabled = settings.autoSyncEnabled,
                    onChange = viewModel::setAutoSyncEnabled,
                )
                KeepAliveSwitchRow(
                    palette = palette,
                    enabled = settings.keepAliveEnabled,
                    onChange = viewModel::setKeepAliveEnabled,
                )
                SyncNowRow(
                    palette = palette,
                    state = syncState,
                    lastAutoSync = lastAutoSync,
                    onSync = viewModel::syncNow,
                    onLogin = onOpenSztu,
                )
            }

            GlassSection(palette, "百宝箱") {
                GlassRow(
                    palette = palette,
                    title = "公文通",
                    subtitle = "学校通知公告 · 按教务/科研/行政/学工/校园筛选",
                    onClick = onOpenNbw,
                )
                GlassRow(
                    palette = palette,
                    title = "图书馆藏查询",
                    subtitle = "查书名 · 作者 · 索书号，看有没有被人借走",
                    onClick = onOpenLibrary,
                )
                GlassRow(
                    palette = palette,
                    title = "今日运气",
                    subtitle = "抽一个 0-100 的数，看看今天顺不顺",
                    onClick = onOpenLuck,
                    last = true,
                )
            }

            GlassSection(palette, "专注") {
                GlassRow(
                    palette = palette,
                    title = "番茄钟",
                    subtitle = "专注 ${pomodoro.settings.focusMinutes} 分钟 + 休息 " +
                        "${pomodoro.settings.breakMinutes} 分钟，结束时通知你",
                    onClick = onOpenPomodoro,
                    last = true,
                )
            }

            GlassSection(palette, "学业") {
                GlassRow(
                    palette = palette,
                    title = "成绩与绩点",
                    subtitle = "课程成绩 · 总绩点 · 排名，可切换学期",
                    onClick = onOpenGrades,
                )
                GlassRow(
                    palette = palette,
                    title = "考试安排",
                    subtitle = "期末考试的时间 · 地点 · 座位号",
                    onClick = onOpenExams,
                    last = true,
                )
            }

            GlassSection(palette, "课表") {
                GlassRow(palette, "学期", semester?.let {
                    "${it.name} · ${viewModel.currentWeekLabel(it)} · 共 ${it.totalWeeks} 周"
                } ?: "未设置", onOpenSemester)
                GlassRow(palette, "节次时间", "每节课的开始 / 结束时间", onOpenSlots)
                GlassRow(palette, "文件导入", "ICS 日历、CSV 表格，导入前可预览", onOpenImport, last = true)
            }

            GlassSection(palette, "页面与底部栏") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("打开 App 先看哪一页", color = palette.textPrimary, fontSize = 15.sp)
                        Text(
                            "下次启动生效，不会把你现在停留的页面拽走",
                            color = palette.textTertiary,
                            fontSize = 11.sp,
                        )
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        NavTab.entries.filter { !it.fixed }.forEach { tab ->
                            GlassChip(
                                label = if (tab == NavTab.WEEK) "本周课表" else tab.label,
                                selected = settings.homeTab == tab,
                                palette = palette,
                            ) { viewModel.setHomeTab(tab) }
                        }
                    }
                }

                HorizontalDivider(
                    modifier = Modifier.padding(start = 18.dp),
                    color = palette.textPrimary.copy(alpha = 0.06f),
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text("底部栏按钮", color = palette.textPrimary, fontSize = 15.sp)
                    Text(
                        "开关只管底部栏显不显示。页面本身永远在，点任意一行都能打开",
                        color = palette.textTertiary,
                        fontSize = 11.sp,
                    )
                }

                NavTab.entries.forEachIndexed { index, tab ->
                    NavSwitchRow(
                        palette = palette,
                        tab = tab,
                        visible = tab in settings.bottomTabs,
                        onToggle = { viewModel.setBottomTabVisible(tab, it) },
                        onOpen = { onOpenTab(tab) },
                        last = index == NavTab.entries.lastIndex,
                    )
                }
            }

            GlassSection(palette, "课前提醒") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("上课前提醒", color = palette.textPrimary, fontSize = 15.sp)
                        Text(
                            if (viewModel.hasNotificationPermission()) {
                                "提前 ${settings.reminderMinutes} 分钟通知"
                            } else {
                                "通知权限未开启，提醒不会出现"
                            },
                            color = palette.textTertiary,
                            fontSize = 11.sp,
                        )
                    }
                    Switch(
                        checked = settings.reminderEnabled,
                        onCheckedChange = { toggleReminder(it) },
                        colors = SwitchDefaults.colors(checkedTrackColor = palette.accent),
                    )
                }

                if (settings.reminderEnabled) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        REMINDER_MINUTE_OPTIONS.forEach { minutes ->
                            GlassChip(
                                label = "$minutes 分",
                                selected = settings.reminderMinutes == minutes,
                                palette = palette,
                            ) { viewModel.setReminderMinutes(minutes) }
                        }
                    }
                }

                if (permissionHint) {
                    Text(
                        "系统没给通知权限，提醒不会显示。可去「设置 → 应用 → 课表 → 通知」里打开。",
                        color = palette.danger,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 18.dp).padding(bottom = 12.dp),
                    )
                }
            }

            GlassSection(palette, "桌面与数据") {
                GlassRow(palette, "桌面小组件", "今日课表 · 4×2 / 4×4", onOpenWidgetGuide)
                GlassRow(palette, "备份与恢复", "导出 JSON，换手机时导回来", onOpenBackup, last = true)
            }

            GlassSection(palette, "外观") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(18.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    GlassChip("跟随系统", settings.themeMode == ThemeMode.SYSTEM, palette) {
                        viewModel.setThemeMode(ThemeMode.SYSTEM)
                    }
                    GlassChip("浅色", settings.themeMode == ThemeMode.LIGHT, palette) {
                        viewModel.setThemeMode(ThemeMode.LIGHT)
                    }
                    GlassChip("深色", settings.themeMode == ThemeMode.DARK, palette) {
                        viewModel.setThemeMode(ThemeMode.DARK)
                    }
                }
                HorizontalDivider(
                    modifier = Modifier.padding(start = 18.dp),
                    color = palette.textPrimary.copy(alpha = 0.06f),
                )
                GlassRow(
                    palette = palette,
                    title = "自定义背景",
                    subtitle = if (hasBackdrop) "已设置 · 点按更换图片" else "选一张照片垫在玻璃下面",
                    onClick = {
                        backdropPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                        )
                    },
                    last = !hasBackdrop,
                )
                if (hasBackdrop) {
                    // 照片和文字天生打架，三档交给用户自己找平衡：
                    // 觉得花就调「淡」，觉得可惜了照片就调「浓」。
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 18.dp, end = 18.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "背景强度",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textPrimary,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            BackdropStrength.entries.forEach { strength ->
                                GlassChip(
                                    label = strength.label,
                                    selected = settings.backdropStrength == strength,
                                    palette = palette,
                                ) {
                                    viewModel.setBackdropStrength(strength)
                                }
                            }
                        }
                        Text(
                            text = "越淡越清楚，越浓越能看清照片本身。",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textTertiary,
                        )
                    }
                    GlassRow(
                        palette = palette,
                        title = "恢复默认背景",
                        subtitle = "回到渐变 + 光斑",
                        onClick = viewModel::clearBackdrop,
                        last = true,
                    )
                }
            }

            GlassSection(palette, "桌面图标") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    LauncherIcon.entries.forEach { icon ->
                        IconOption(
                            icon = icon,
                            selected = launcherIcon == icon,
                            palette = palette,
                            onClick = { viewModel.setLauncherIcon(icon) },
                        )
                    }
                }
                HorizontalDivider(
                    modifier = Modifier.padding(start = 18.dp),
                    color = palette.textPrimary.copy(alpha = 0.06f),
                )
                GlassRow(
                    palette = palette,
                    title = "自定义图标",
                    subtitle = "从相册选一张图当图标",
                    onClick = {
                        iconPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                        )
                    },
                    last = true,
                )
                // 说明写成正文而不是一行可点条目：它没有下一步动作，
                // 做成带箭头的条目只会让人反复去点，然后发现点了没反应。
                Text(
                    text = "Android 不允许直接换掉应用图标本身，所以自定义会生成一个桌面快捷方式。" +
                        "换任意一款图标后，桌面都可能重排一次，把图标拖回原处就行。",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textTertiary,
                    modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 10.dp, bottom = 16.dp),
                )
            }

            GlassSection(palette, "其他") {
                GlassRow(palette, "隐私说明", "数据存在哪、发去哪", onOpenPrivacy)
                GlassRow(palette, "关于", "版本 ${BuildConfig.VERSION_NAME}", onOpenAbout, last = true)
            }
        }
}

/** 教务系统同步的入口做成整块高亮卡片，它现在是这个 App 最主要的功能。 */
@Composable
private fun SyncHeroCard(palette: GlassPalette, sztuSemester: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(26.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                Brush.linearGradient(
                    listOf(
                        palette.accent.copy(alpha = if (palette.isDark) 0.42f else 0.86f),
                        (if (palette.isDark) Color(0xFF6E5BD8) else Color(0xFF7B62FF))
                            .copy(alpha = if (palette.isDark) 0.38f else 0.86f),
                    ),
                ),
            )
            .border(1.dp, Color.White.copy(alpha = 0.35f), shape)
            .clickable(onClick = onClick)
            .padding(20.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "同步学校教务系统",
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    sztuSemester.takeIf { it.isNotBlank() }?.let { "已同步 · $it" }
                        ?: "登录一次，自动抓取整学期课表",
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 12.sp,
                )
            }
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = Color.White,
            )
        }
    }
}

@Composable
private fun GlassSection(
    palette: GlassPalette,
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            title,
            color = palette.textTertiary,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(start = 8.dp),
        )
        GlassCard(Modifier.fillMaxWidth(), cornerRadius = 22.dp) {
            Column(content = content)
        }
    }
}

/**
 * 图标选项：底色方块 + 前景 vector。
 *
 * 预览是「拼」出来的，不是直接画 adaptive-icon —— 见 [LauncherIcon.foregroundRes] 的注释。
 * 比例和真实图标一致（前景 108 视图里图形占 60），所以预览看起来多大，桌面就是多大。
 */
@Composable
private fun IconOption(
    icon: LauncherIcon,
    selected: Boolean,
    palette: GlassPalette,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = Modifier
            .width(60.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(shape)
                .background(Color(icon.backgroundColor))
                .then(
                    if (selected) {
                        Modifier.border(2.dp, palette.accent, shape)
                    } else {
                        Modifier.border(1.dp, palette.glassBorderBottom, shape)
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(icon.foregroundRes),
                contentDescription = icon.label,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Text(
            text = icon.label,
            fontSize = 11.sp,
            color = if (selected) palette.accent else palette.textSecondary,
        )
    }
}

/**
 * 页面 / 底部栏开关的一行。
 *
 * 「关了底部栏按钮」和「页面打不开了」必须是两件事。这一行同时干这两件事：
 * 点整行 → 打开那个页面（不论它在不在底部栏），点右边的开关 → 只控制底部栏显不显示。
 * 1.0.5 只让「已收起」的行可点，等于给用户一条潜规则：先关掉才能点开，
 * 反过来就点不动 —— 那行看起来就是个普通设置项，谁也不会想到它是个入口。
 */
@Composable
private fun NavSwitchRow(
    palette: GlassPalette,
    tab: NavTab,
    visible: Boolean,
    onToggle: (Boolean) -> Unit,
    onOpen: () -> Unit,
    last: Boolean,
) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = !tab.fixed, onClick = onOpen)
                .padding(start = 18.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = tab.icon(),
                contentDescription = null,
                tint = if (visible) palette.textSecondary else palette.textTertiary,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(tab.label, color = palette.textPrimary, fontSize = 15.sp)
                Text(tab.hint(visible), color = palette.textTertiary, fontSize = 11.sp)
            }
            if (tab.fixed) {
                Text("固定", color = palette.textTertiary, fontSize = 11.sp)
                Spacer(Modifier.width(10.dp))
            } else {
                Switch(
                    checked = visible,
                    onCheckedChange = onToggle,
                    colors = SwitchDefaults.colors(checkedTrackColor = palette.accent),
                )
                Icon(
                    Icons.Filled.ChevronRight,
                    contentDescription = null,
                    tint = palette.textTertiary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        if (!last) {
            HorizontalDivider(
                modifier = Modifier.padding(start = 48.dp),
                color = palette.textPrimary.copy(alpha = 0.06f),
            )
        }
    }
}

@Composable
private fun GlassRow(
    palette: GlassPalette,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    last: Boolean = false,
) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, color = palette.textPrimary, fontSize = 15.sp)
                Text(subtitle, color = palette.textTertiary, fontSize = 11.sp)
            }
            Icon(
                Icons.Filled.ChevronRight,
                contentDescription = null,
                tint = palette.textTertiary,
                modifier = Modifier.size(18.dp),
            )
        }
        if (!last) {
            HorizontalDivider(
                modifier = Modifier.padding(start = 18.dp),
                color = palette.textPrimary.copy(alpha = 0.06f),
            )
        }
    }
}

/**
 * 「每周日自动同步」的开关行。
 *
 * 副标题把"不用你点确认"写明：这是用户唯一会担心的点
 * ——"自动改我的课表，会不会把我自己加的东西弄没"。
 */
@Composable
private fun AutoSyncSwitchRow(
    palette: GlassPalette,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("每周日自动同步", color = palette.textPrimary, fontSize = 15.sp)
                Text(
                    "周日中午拉一次教务课表，调课直接改过来，不再问你",
                    color = palette.textTertiary,
                    fontSize = 11.sp,
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = onChange,
                colors = SwitchDefaults.colors(checkedTrackColor = palette.accent),
            )
        }
        HorizontalDivider(
            modifier = Modifier.padding(start = 18.dp),
            color = palette.textPrimary.copy(alpha = 0.06f),
        )
    }
}

/**
 * 「保持登录」的开关行。
 *
 * 这一行解决的是最烦人的那种问题：什么也没干，只是隔了一节课再查成绩，又要输密码。
 * 不是我们做错了什么 —— 学校那边的会话几十分钟就过期。既然它按"最后访问时间"算，
 * 就定期去碰一下，别让它过期。
 */
@Composable
private fun KeepAliveSwitchRow(
    palette: GlassPalette,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("保持登录", color = palette.textPrimary, fontSize = 15.sp)
                Text(
                    "每 20 分钟给教务发个心跳（夜里不发），查成绩、看考试就不用反复登录",
                    color = palette.textTertiary,
                    fontSize = 11.sp,
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = onChange,
                colors = SwitchDefaults.colors(checkedTrackColor = palette.accent),
            )
        }
        HorizontalDivider(
            modifier = Modifier.padding(start = 18.dp),
            color = palette.textPrimary.copy(alpha = 0.06f),
        )
    }
}

/**
 * 「立即检查更新」那一行。
 *
 * 这一版的重点不是长得好看，而是**点下去有回应**：
 * 以前它只是往后台丢一个任务就返回，用户点完什么也看不见 ——
 * 网络慢、会话过期、开关关着，全都长成"检查更新失败"。
 * 现在结果直接写在这一行下面，需要登录时还给一个能点的入口。
 */
@Composable
private fun SyncNowRow(
    palette: GlassPalette,
    state: SettingsViewModel.SyncUiState,
    lastAutoSync: Long,
    onSync: () -> Unit,
    onLogin: () -> Unit,
) {
    val running = state is SettingsViewModel.SyncUiState.Running
    val subtitle = if (lastAutoSync <= 0L) {
        "还没自动同步过 · 登录学校账号后每周日自动拉"
    } else {
        "上次自动同步 " + java.time.Instant.ofEpochMilli(lastAutoSync)
            .atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("M-d HH:mm"))
    }

    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = !running, onClick = onSync)
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    if (running) "正在检查更新…" else "立即检查更新",
                    color = palette.textPrimary,
                    fontSize = 15.sp,
                )
                Text(subtitle, color = palette.textTertiary, fontSize = 11.sp)
            }
            if (running) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = palette.accent,
                )
            } else {
                Icon(
                    Icons.Filled.ChevronRight,
                    contentDescription = null,
                    tint = palette.textTertiary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        when (state) {
            SettingsViewModel.SyncUiState.Idle,
            SettingsViewModel.SyncUiState.Running,
            -> Unit

            is SettingsViewModel.SyncUiState.Ok -> StatusLine(
                text = state.text,
                color = palette.accent,
                modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 12.dp),
            )

            is SettingsViewModel.SyncUiState.Error -> StatusLine(
                text = state.text,
                color = palette.danger,
                modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 12.dp),
            )

            is SettingsViewModel.SyncUiState.NeedLogin -> Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, end = 18.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StatusLine(
                    text = state.text,
                    color = palette.textSecondary,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "去登录",
                    color = palette.accent,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onLogin)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }
        }

        HorizontalDivider(
            color = palette.textPrimary.copy(alpha = 0.06f),
        )
    }
}

@Composable
private fun StatusLine(text: String, color: Color, modifier: Modifier = Modifier) {
    Text(text = text, color = color, fontSize = 11.sp, modifier = modifier)
}

@Composable
private fun GlassChip(
    label: String,
    selected: Boolean,
    palette: GlassPalette,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(if (selected) palette.accentSoft else Color.Transparent)
            .border(
                width = 1.dp,
                color = if (selected) palette.accent.copy(alpha = 0.5f) else palette.textPrimary.copy(alpha = 0.10f),
                shape = shape,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 8.dp),
    ) {
        Text(
            label,
            color = if (selected) palette.accent else palette.textSecondary,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}
