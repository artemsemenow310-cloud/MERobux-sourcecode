package com.example.robuxclicker

import android.content.Context
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.random.Random

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            RobuxClickerApp()
        }
    }
}

// =========================================================================
// 🌐 НАСТРОЙКА ОНЛАЙН-СЕРВЕРА (FIREBASE REALTIME DATABASE REST API)
// Чтобы лидерборд был общим для всех телефонов в мире:
// 1. Зайди на console.firebase.google.com -> Создай проект -> Realtime Database (в режиме Test Mode)
// 2. Скопируй ссылку своей базы (например: "https://my-robux-game-default-rtdb.firebaseio.com")
// 3. Вставь её ниже в DEFAULT_SERVER_URL или прямо внутри приложения в окне настройки сервера!
// =========================================================================
const val DEFAULT_SERVER_URL = ""

// --- МОДЕЛИ ДАННЫХ ---

data class LeaderboardPlayer(
    val username: String,
    val robux: Long,
    val rebirths: Int,
    val isCurrentUser: Boolean = false
)

data class GameTheme(
    val id: String,
    val name: String,
    val cost: Long,
    val bgColor: Color,
    val cardColor: Color,
    val primaryColor: Color,
    val textColor: Color,
    val icon: String
)

data class ShopItem(
    val id: Int,
    val name: String,
    val description: String,
    val emoji: String,
    val baseCost: Long,
    val basePower: Long,
    val isAuto: Boolean,
    var count: Int = 0
) {
    val currentCost: Long
        get() = (baseCost * 1.15.pow(count.toDouble())).toLong()
}

data class FloatingText(
    val id: Long,
    val text: String,
    val x: Float,
    val y: Float
)

// --- СЕТЕВОЙ МЕНЕДЖЕР ДЛЯ ОНЛАЙН ЛИДЕРБОРДА ---
object CloudServer {
    // Отправка данных игрока на сервер
    suspend fun syncPlayerToServer(
        serverUrl: String,
        username: String,
        robux: Long,
        rebirths: Int,
        prefs: android.content.SharedPreferences
    ) {
        // Всегда сохраняем в локальную базу устройства (на случай отсутствия интернета)
        val localJsonStr = prefs.getString("local_leaderboard_db", "{}") ?: "{}"
        try {
            val localDb = JSONObject(localJsonStr)
            val playerObj = JSONObject().apply {
                put("robux", robux)
                put("rebirths", rebirths)
            }
            localDb.put(username, playerObj)
            prefs.edit().putString("local_leaderboard_db", localDb.toString()).apply()
        } catch (_: Exception) {}

        // Если указан URL реального облачного сервера (Firebase), отправляем по интернету
        if (serverUrl.isBlank() || !serverUrl.startsWith("https://")) return

        withContext(Dispatchers.IO) {
            try {
                val cleanUrl = serverUrl.trimEnd('/')
                val safeUser = URLEncoder.encode(username, "UTF-8")
                val url = URL("$cleanUrl/leaderboard/$safeUser.json")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "PUT"
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    doOutput = true
                    connectTimeout = 5000
                    readTimeout = 5000
                }
                val payload = JSONObject().apply {
                    put("username", username)
                    put("robux", robux)
                    put("rebirths", rebirths)
                    put("updatedAt", System.currentTimeMillis())
                }.toString()

                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload) }
                conn.responseCode // Выполняем запрос
                conn.disconnect()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    // Получение списка всех игроков с сервера
    suspend fun fetchLeaderboard(
        serverUrl: String,
        currentUser: String,
        prefs: android.content.SharedPreferences
    ): List<LeaderboardPlayer> {
        val playersMap = mutableMapOf<String, LeaderboardPlayer>()

        // 1. Загружаем всех зарегистрированных игроков из памяти
        val localJsonStr = prefs.getString("local_leaderboard_db", "{}") ?: "{}"
        try {
            val localDb = JSONObject(localJsonStr)
            val keys = localDb.keys()
            while (keys.hasNext()) {
                val uName = keys.next()
                val obj = localDb.getJSONObject(uName)
                playersMap[uName] = LeaderboardPlayer(
                    username = uName,
                    robux = obj.optLong("robux", 0L),
                    rebirths = obj.optInt("rebirths", 0),
                    isCurrentUser = uName.equals(currentUser, ignoreCase = true)
                )
            }
        } catch (_: Exception) {}

        // 2. Если подключен облачный сервер Firebase — скачиваем всех реальных онлайн-игроков!
        if (serverUrl.isNotBlank() && serverUrl.startsWith("https://")) {
            withContext(Dispatchers.IO) {
                try {
                    val cleanUrl = serverUrl.trimEnd('/')
                    val url = URL("$cleanUrl/leaderboard.json")
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 5000
                        readTimeout = 5000
                    }
                    if (conn.responseCode == 200) {
                        val response = conn.inputStream.bufferedReader().use { it.readText() }
                        if (response != "null" && response.isNotBlank()) {
                            val json = JSONObject(response)
                            val keys = json.keys()
                            while (keys.hasNext()) {
                                val key = keys.next()
                                val item = json.optJSONObject(key)
                                if (item != null) {
                                    val name = item.optString("username", key)
                                    val rbx = item.optLong("robux", 0L)
                                    val reb = item.optInt("rebirths", 0)
                                    playersMap[name] = LeaderboardPlayer(
                                        username = name,
                                        robux = rbx,
                                        rebirths = reb,
                                        isCurrentUser = name.equals(currentUser, ignoreCase = true)
                                    )
                                }
                            }
                        }
                    }
                    conn.disconnect()
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }

        // Сортируем по количеству Робуксов (от большего к меньшему)
        return playersMap.values.sortedWith(
            compareByDescending<LeaderboardPlayer> { it.rebirths }
                .thenByDescending { it.robux }
        )
    }
}

// --- СПИСОК ТЕМ ---
val gameThemes = listOf(
    GameTheme("white", "Светлая (Стандарт)", 0, Color(0xFFF4F6F9), Color(0xFFFFFFFF), Color(0xFF00A2FF), Color(0xFF1A1A1A), "⚪"),
    GameTheme("dark", "Темная Ночь", 100, Color(0xFF121212), Color(0xFF1E1E1E), Color(0xFF00E676), Color(0xFFFFFFFF), "⚫"),
    GameTheme("red", "Красный Рубин", 200, Color(0xFF2B0909), Color(0xFF421010), Color(0xFFFF1744), Color(0xFFFFEBEE), "🔴"),
    GameTheme("emerald", "Изумрудный Робукс", 1000, Color(0xFF072112), Color(0xFF0E3820), Color(0xFF00E676), Color(0xFFE8F5E9), "🟢"),
    GameTheme("cyber", "Киберпанк Неон", 5000, Color(0xFF0D0221), Color(0xFF19053B), Color(0xFFFF007F), Color(0xFF00F0FF), "🟣"),
    GameTheme("gold", "Золотой Доминус", 25000, Color(0xFF241E09), Color(0xFF3B3110), Color(0xFFFFD700), Color(0xFFFFFDE7), "🟡"),
    GameTheme("ocean", "Глубокий Океан", 100000, Color(0xFF041B2D), Color(0xFF092C47), Color(0xFF00B0FF), Color(0xFFE1F5FE), "🔵"),
    GameTheme("matrix", "Матрица Хакера", 500000, Color(0xFF000000), Color(0xFF0A1F0A), Color(0xFF00FF00), Color(0xFF00FF00), "💻")
)

// --- ГЕНЕРАЦИЯ 52 ПРЕДМЕТОВ МАГАЗИНА ---
fun getInitialShopItems(): List<ShopItem> = listOf(
    // КЛИК (26 штук)
    ShopItem(1, "Курсор Нуба", "+1 к клику", "👆", 15, 1, false),
    ShopItem(2, "Мышка Бэкона", "+2 к клику", "🖱️", 50, 2, false),
    ShopItem(3, "Пружина Скорости", "+5 к клику", "🌀", 150, 5, false),
    ShopItem(4, "Грави-Пружина", "+12 к клику", "🚀", 400, 12, false),
    ShopItem(5, "Меч из SFOTH", "+25 к клику", "⚔️", 1000, 25, false),
    ShopItem(6, "Золотой Бумбокс", "+60 к клику", "📻", 2500, 60, false),
    ShopItem(7, "Автокликер с Ютуба", "+150 к клику", "⚡", 6000, 150, false),
    ShopItem(8, "Ковер-Самолет", "+350 к клику", "🧞", 15000, 350, false),
    ShopItem(9, "Питомец Собака", "+800 к клику", "🐶", 40000, 800, false),
    ShopItem(10, "Неоновый Единорог", "+2 000 к клику", "🦄", 100000, 2000, false),
    ShopItem(11, "Мега-Неон Дракон", "+5 000 к клику", "🐉", 250000, 5000, false),
    ShopItem(12, "Фрукт Пламени", "+12 000 к клику", "🔥", 600000, 12000, false),
    ShopItem(13, "Фрукт Будды", "+30 000 к клику", "🧘", 1500000, 30000, false),
    ShopItem(14, "Фрукт Кицунэ", "+75 000 к клику", "🦊", 4000000, 75000, false),
    ShopItem(15, "Нож Годзиллы (MM2)", "+200K к клику", "🔪", 10000000, 200000, false),
    ShopItem(16, "Хрома Пистолет", "+500K к клику", "🔫", 25000000, 500000, false),
    ShopItem(17, "Перчатка Бога", "+1.2M к клику", "🥊", 60000000, 1200000, false),
    ShopItem(18, "Скрипт из Pastebin", "+3M к клику", "📜", 150000000, 3000000, false),
    ShopItem(19, "Инструмент BTools", "+8M к клику", "🔨", 400000000, 8000000, false),
    ShopItem(20, "HD Админ-Панель", "+20M к клику", "💻", 1000000000, 20000000, false),
    ShopItem(21, "Шляпа Валькирия", "+55M к клику", "🪖", 2500000000, 55000000, false),
    ShopItem(22, "Корона Домино", "+150M к клику", "👑", 6000000000, 150000000, false),
    ShopItem(23, "Dominus Empyreus", "+400M к клику", "🎭", 15000000000, 400000000, false),
    ShopItem(24, "Dominus Frigidus", "+1B к клику", "❄️", 40000000000, 1000000000, false),
    ShopItem(25, "Бан-Хаммер Админа", "+2.5B к клику", "⚒️", 100000000000, 2500000000, false),
    ShopItem(26, "Кнопка Давида Базуки", "+10B к клику", "🚨", 300000000000, 10000000000, false),

    // АВТО-ДОХОД В СЕКУНДУ (26 штук)
    ShopItem(27, "Табличка в Pls Donate", "+2 в сек.", "🪧", 25, 2, true),
    ShopItem(28, "Стойка с лимонадом", "+6 в сек.", "🍋", 100, 6, true),
    ShopItem(29, "Простой Обби", "+15 в сек.", "🏃", 300, 15, true),
    ShopItem(30, "Мега Обби (500 этапов)", "+40 в сек.", "🌈", 800, 40, true),
    ShopItem(31, "Дом в Брукхейвене", "+100 в сек.", "🏠", 2000, 100, true),
    ShopItem(32, "Ограбление Банка", "+250 в сек.", "🏦", 5000, 250, true),
    ShopItem(33, "Тайкун Супергероев", "+650 в сек.", "🦸", 12000, 650, true),
    ShopItem(34, "Фабрика Робуксов", "+1 600 в сек.", "🏭", 30000, 1600, true),
    ShopItem(35, "Симулятор Качка", "+4 000 в сек.", "💪", 75000, 4000, true),
    ShopItem(36, "Трейд-Бот Лимиток", "+10 000 в сек.", "🤖", 200000, 10000, true),
    ShopItem(37, "Выпуск UGC Вещи", "+25 000 в сек.", "🎩", 500000, 25000, true),
    ShopItem(38, "Популярный Плейс", "+65 000 в сек.", "🎮", 1200000, 65000, true),
    ShopItem(39, "Коллаба с Ютубером", "+170K в сек.", "📹", 3000000, 170000, true),
    ShopItem(40, "Собственная Студия", "+450K в сек.", "🏢", 8000000, 450000, true),
    ShopItem(41, "Сервер в Подвале", "+1.2M в сек.", "🖧", 20000000, 1200000, true),
    ShopItem(42, "Премиум Подписки", "+3M в сек.", "💎", 50000000, 3000000, true),
    ShopItem(43, "Крипто-Ферма Блоксов", "+8M в сек.", "⛏️", 120000000, 8000000, true),
    ShopItem(44, "ИИ Генератор Игр", "+22M в сек.", "🧠", 300000000, 22000000, true),
    ShopItem(45, "Дата-Центр Roblox", "+60M в сек.", "🌐", 800000000, 60000000, true),
    ShopItem(46, "Квантовый Сервер", "+160M в сек.", "⚛️", 2000000000, 160000000, true),
    ShopItem(47, "Спутник в Космосе", "+450M в сек.", "🛰️", 5000000000, 450000000, true),
    ShopItem(48, "База на Луне", "+1.2B в сек.", "🌑", 15000000000, 1200000000, true),
    ShopItem(49, "Колонизация Марса", "+3.5B в сек.", "🪐", 40000000000, 3500000000, true),
    ShopItem(50, "Машина Времени", "+10B в сек.", "⏳", 100000000000, 10000000000, true),
    ShopItem(51, "Мультивселенная", "+30B в сек.", "🌌", 300000000000, 30000000000, true),
    ShopItem(52, "Чёрная Дыра Робуксов", "+100B в сек.", "🕳️", 1000000000000, 100000000000, true)
)

// Форматирование больших чисел
fun formatNum(num: Long): String {
    if (num < 1000) return num.toString()
    val exp = (Math.log(num.toDouble()) / Math.log(1000.0)).toInt().coerceAtMost(5)
    val suffix = "KMBTQaQi"[exp - 1]
    return String.format("%.1f%c", num / 1000.0.pow(exp.toDouble()), suffix)
}

@Composable
fun RobuxClickerApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("robux_prefs", Context.MODE_PRIVATE) }

    // Авторизация и Предупреждение
    var currentUser by remember { mutableStateOf(prefs.getString("current_user", null)) }
    var showDisclaimerDialog by remember { mutableStateOf(false) }

    // Адрес облачного сервера
    var serverUrl by remember {
        mutableStateOf(prefs.getString("server_url", DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL)
    }

    // Загрузка данных конкретного пользователя
    fun loadUserKey(key: String) = "${currentUser}_$key"

    var robux by remember(currentUser) {
        mutableLongStateOf(if (currentUser != null) prefs.getLong(loadUserKey("robux"), 0L) else 0L)
    }
    var totalClicks by remember(currentUser) {
        mutableLongStateOf(if (currentUser != null) prefs.getLong(loadUserKey("clicks"), 0L) else 0L)
    }
    var rebirths by remember(currentUser) {
        mutableIntStateOf(if (currentUser != null) prefs.getInt(loadUserKey("rebirths"), 0) else 0)
    }

    // Темы
    var currentThemeId by remember(currentUser) {
        mutableStateOf(
            if (currentUser != null) prefs.getString(loadUserKey("theme_id"), "white") ?: "white"
            else "white"
        )
    }
    var unlockedThemes by remember(currentUser) {
        mutableStateOf(
            if (currentUser != null) prefs.getStringSet(loadUserKey("unlocked_themes"), setOf("white")) ?: setOf("white")
            else setOf("white")
        )
    }
    val theme = gameThemes.find { it.id == currentThemeId } ?: gameThemes[0]

    // Промокоды
    var usedPromos by remember(currentUser) {
        mutableStateOf(
            if (currentUser != null) prefs.getStringSet(loadUserKey("used_promos"), emptySet()) ?: emptySet()
            else emptySet()
        )
    }

    // Магазин
    val shopItems = remember(currentUser) {
        val list = getInitialShopItems().toMutableStateList()
        if (currentUser != null) {
            list.forEachIndexed { index, item ->
                val savedCount = prefs.getInt("${currentUser}_item_${item.id}", 0)
                list[index] = item.copy(count = savedCount)
            }
        }
        list
    }

    // Вычисление силы клика и авто-дохода
    val multiplier = 1 + rebirths
    val clickPower = (1L + shopItems.filter { !it.isAuto }.sumOf { it.basePower * it.count }) * multiplier
    val autoPower = (shopItems.filter { it.isAuto }.sumOf { it.basePower * it.count }) * multiplier

    // Функция сохранения и синхронизации с сервером
    fun saveGame(syncOnline: Boolean = false) {
        val user = currentUser ?: return
        prefs.edit().apply {
            putString("current_user", user)
            putLong("${user}_robux", robux)
            putLong("${user}_clicks", totalClicks)
            putInt("${user}_rebirths", rebirths)
            putString("${user}_theme_id", currentThemeId)
            putStringSet("${user}_unlocked_themes", unlockedThemes)
            putStringSet("${user}_used_promos", usedPromos)
            shopItems.forEach { putInt("${user}_item_${it.id}", it.count) }
            apply()
        }
        scope.launch {
            CloudServer.syncPlayerToServer(
                serverUrl = if (syncOnline) serverUrl else "",
                username = user,
                robux = robux,
                rebirths = rebirths,
                prefs = prefs
            )
        }
    }

    // Авто-кликер каждую секунду + периодическая отправка рекорда на сервер
    var secondsCounter by remember { mutableIntStateOf(0) }
    LaunchedEffect(autoPower, currentUser, serverUrl) {
        while (true) {
            delay(1000L)
            if (currentUser != null) {
                if (autoPower > 0) {
                    robux += autoPower
                }
                secondsCounter++
                // Каждые 5 секунд синхронизируем баланс с онлайн-сервером
                saveGame(syncOnline = (secondsCounter % 5 == 0))
            }
        }
    }

    val bgColor by animateColorAsState(theme.bgColor, label = "bg")
    var currentTab by remember { mutableIntStateOf(0) }

    // --- ДИАЛОГ ПРЕДУПРЕЖДЕНИЯ О РОБУКСАХ ---
    if (showDisclaimerDialog) {
        AlertDialog(
            onDismissRequest = { /* Нельзя закрыть мимо кнопки */ },
            containerColor = Color(0xFF1E293B),
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("⚠️ ", fontSize = 26.sp)
                    Text(
                        text = "Важное предупреждение!",
                        color = Color(0xFFFFD700),
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 20.sp
                    )
                }
            },
            text = {
                Text(
                    text = "Добро пожаловать, $currentUser!\n\n" +
                            "Обратите внимание: данное приложение является фанатской игрой-кликером (симулятором).\n\n" +
                            "❌ Заработанные здесь Робуксы (R$) являются виртуальными и НЕ начисляются на ваш настоящий аккаунт в Roblox!\n\n" +
                            "✅ Соревнуйтесь с другими игроками в глобальном Лидерборде, открывайте темы и станьте №1 на сервере!",
                    color = Color.White,
                    fontSize = 15.sp,
                    lineHeight = 21.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = { showDisclaimerDialog = false },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E676)),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Я ВСЁ ПОНЯЛ, ИГРАТЬ!",
                        color = Color.Black,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
            }
        )
    }

    if (currentUser == null) {
        AuthScreen(
            prefs = prefs,
            onLoginSuccess = { username, isNewRegistration ->
                currentUser = username
                if (isNewRegistration) {
                    prefs.edit().putLong("${username}_robux", 50L).apply()
                }
                showDisclaimerDialog = true // Показываем предупреждение!
                scope.launch {
                    val startRobux = prefs.getLong("${username}_robux", 0L)
                    val startRebirths = prefs.getInt("${username}_rebirths", 0)
                    CloudServer.syncPlayerToServer(serverUrl, username, startRobux, startRebirths, prefs)
                }
            }
        )
    } else {
        Scaffold(
            containerColor = bgColor,
            bottomBar = {
                NavigationBar(
                    containerColor = theme.cardColor,
                    tonalElevation = 8.dp
                ) {
                    val navItems = listOf(
                        Triple("Кликер", "💎", 0),
                        Triple("Магазин", "🛒", 1),
                        Triple("Топ", "🏆", 2),
                        Triple("Темы", "🎨", 3),
                        Triple("Профиль", "👤", 4)
                    )
                    navItems.forEach { (label, emojiIcon, index) ->
                        NavigationBarItem(
                            selected = currentTab == index,
                            onClick = { currentTab = index },
                            icon = { Text(text = emojiIcon, fontSize = 19.sp) },
                            label = { Text(label, fontSize = 10.sp, fontWeight = FontWeight.Bold) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = theme.primaryColor,
                                selectedTextColor = theme.primaryColor,
                                unselectedIconColor = theme.textColor.copy(alpha = 0.5f),
                                unselectedTextColor = theme.textColor.copy(alpha = 0.5f),
                                indicatorColor = theme.primaryColor.copy(alpha = 0.15f)
                            )
                        )
                    }
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                when (currentTab) {
                    0 -> ClickerScreen(
                        robux = robux,
                        clickPower = clickPower,
                        autoPower = autoPower,
                        rebirths = rebirths,
                        theme = theme,
                        onClick = {
                            robux += clickPower
                            totalClicks++
                            saveGame(syncOnline = false)
                        }
                    )
                    1 -> ShopScreen(
                        robux = robux,
                        shopItems = shopItems,
                        theme = theme,
                        multiplier = multiplier,
                        onBuy = { index ->
                            val item = shopItems[index]
                            if (robux >= item.currentCost) {
                                robux -= item.currentCost
                                shopItems[index] = item.copy(count = item.count + 1)
                                saveGame(syncOnline = true)
                            }
                        }
                    )
                    2 -> LeaderboardScreen(
                        currentUser = currentUser ?: "",
                        robux = robux,
                        rebirths = rebirths,
                        theme = theme,
                        serverUrl = serverUrl,
                        prefs = prefs,
                        onUpdateServerUrl = { newUrl ->
                            serverUrl = newUrl.trim()
                            prefs.edit().putString("server_url", serverUrl).apply()
                            saveGame(syncOnline = true)
                        }
                    )
                    3 -> ThemesScreen(
                        robux = robux,
                        currentTheme = theme,
                        unlockedThemes = unlockedThemes,
                        onSelectOrBuy = { selectedTheme ->
                            if (unlockedThemes.contains(selectedTheme.id)) {
                                currentThemeId = selectedTheme.id
                                saveGame()
                            } else if (robux >= selectedTheme.cost) {
                                robux -= selectedTheme.cost
                                unlockedThemes = unlockedThemes + selectedTheme.id
                                currentThemeId = selectedTheme.id
                                saveGame(syncOnline = true)
                            } else {
                                Toast.makeText(context, "Недостаточно Робуксов!", Toast.LENGTH_SHORT).show()
                            }
                        }
                    )
                    4 -> ProfileAndExtrasScreen(
                        username = currentUser ?: "Игрок",
                        robux = robux,
                        totalClicks = totalClicks,
                        rebirths = rebirths,
                        theme = theme,
                        usedPromos = usedPromos,
                        onAddRobux = { amount ->
                            robux += amount
                            saveGame(syncOnline = true)
                        },
                        onUsePromo = { code, reward ->
                            usedPromos = usedPromos + code
                            robux += reward
                            saveGame(syncOnline = true)
                        },
                        onRebirth = { cost ->
                            if (robux >= cost) {
                                robux = 0
                                rebirths++
                                shopItems.forEachIndexed { i, item ->
                                    shopItems[i] = item.copy(count = 0)
                                }
                                saveGame(syncOnline = true)
                                Toast.makeText(context, "Успешное перерождение! Множитель x${rebirths + 1}", Toast.LENGTH_LONG).show()
                            }
                        },
                        onLogout = {
                            saveGame(syncOnline = true)
                            currentUser = null
                            prefs.edit().remove("current_user").apply()
                        }
                    )
                }
            }
        }
    }
}

// --- ЭКРАН: ОНЛАЙН ЛИДЕРБОРД (ТОП СЕРВЕРА) ---
@Composable
fun LeaderboardScreen(
    currentUser: String,
    robux: Long,
    rebirths: Int,
    theme: GameTheme,
    serverUrl: String,
    prefs: android.content.SharedPreferences,
    onUpdateServerUrl: (String) -> Unit
) {
    val scope = rememberCoroutineScope()
    var players by remember { mutableStateOf<List<LeaderboardPlayer>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var showServerDialog by remember { mutableStateOf(false) }
    var urlInput by remember { mutableStateOf(serverUrl) }

    fun refreshLeaderboard() {
        scope.launch {
            isLoading = true
            CloudServer.syncPlayerToServer(serverUrl, currentUser, robux, rebirths, prefs)
            players = CloudServer.fetchLeaderboard(serverUrl, currentUser, prefs)
            isLoading = false
        }
    }

    LaunchedEffect(serverUrl) {
        refreshLeaderboard()
    }

    if (showServerDialog) {
        AlertDialog(
            onDismissRequest = { showServerDialog = false },
            containerColor = Color(0xFF1E293B),
            title = {
                Text("🌐 Подключение Онлайн-Сервера", color = Color.White, fontWeight = FontWeight.Bold)
            },
            text = {
                Column {
                    Text(
                        text = "Чтобы игроки со всех телефонов видели друг друга в реальном времени, вставь ссылку на свою базу Firebase Realtime Database (например: https://my-game-default-rtdb.firebaseio.com):",
                        color = Color.LightGray,
                        fontSize = 13.sp
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        placeholder = { Text("https://...firebaseio.com", color = Color.Gray) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color(0xFF00E676)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onUpdateServerUrl(urlInput)
                        showServerDialog = false
                        refreshLeaderboard()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E676))
                ) {
                    Text("Сохранить", color = Color.Black, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showServerDialog = false }) {
                    Text("Отмена", color = Color.White)
                }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        // Шапка Лидерборда
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "🏆 Топ Игроков",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = theme.textColor
                )
                Text(
                    text = if (serverUrl.isNotBlank()) "🟢 Онлайн-сервер активен" else "📡 Локальный сервер (Настрой облако ->)",
                    fontSize = 12.sp,
                    color = if (serverUrl.isNotBlank()) Color(0xFF00E676) else theme.primaryColor
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { showServerDialog = true },
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("🌐 Сервер", color = theme.textColor, fontSize = 12.sp)
                }
                Button(
                    onClick = { refreshLeaderboard() },
                    colors = ButtonDefaults.buttonColors(containerColor = theme.primaryColor),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text("🔄", fontSize = 16.sp)
                }
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        if (isLoading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = theme.primaryColor)
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                itemsIndexed(players) { index, player ->
                    val rank = index + 1
                    val medal = when (rank) {
                        1 -> "🥇"
                        2 -> "🥈"
                        3 -> "🥉"
                        else -> "#$rank"
                    }

                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(
                                width = if (player.isCurrentUser) 2.dp else 0.dp,
                                color = if (player.isCurrentUser) theme.primaryColor else Color.Transparent,
                                shape = RoundedCornerShape(16.dp)
                            ),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = theme.cardColor),
                        elevation = CardDefaults.cardElevation(4.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(CircleShape)
                                        .background(theme.bgColor),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = medal,
                                        fontSize = if (rank <= 3) 22.sp else 15.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = theme.textColor
                                    )
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Column {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = player.username,
                                            fontSize = 17.sp,
                                            fontWeight = FontWeight.ExtraBold,
                                            color = theme.textColor
                                        )
                                        if (player.isCurrentUser) {
                                            Spacer(modifier = Modifier.width(6.dp))
                                            Text(
                                                text = "(Ты)",
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = theme.primaryColor
                                            )
                                        }
                                    }
                                    Text(
                                        text = "🔥 Перерождений: ${player.rebirths} (x${player.rebirths + 1})",
                                        fontSize = 12.sp,
                                        color = theme.textColor.copy(alpha = 0.65f)
                                    )
                                }
                            }

                            Text(
                                text = "${formatNum(player.robux)} R$",
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Black,
                                color = theme.primaryColor
                            )
                        }
                    }
                }
            }
        }
    }
}

// --- ЭКРАН 0: АВТОРИЗАЦИЯ И РЕГИСТРАЦИЯ ---
@Composable
fun AuthScreen(
    prefs: android.content.SharedPreferences,
    onLoginSuccess: (String, Boolean) -> Unit
) {
    val context = LocalContext.current
    var isLogin by remember { mutableStateOf(true) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF0F2027), Color(0xFF203A43), Color(0xFF2C5364))
                )
            ),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth(0.88f)
                .shadow(16.dp, RoundedCornerShape(24.dp)),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B))
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                RobuxCoinCanvas(modifier = Modifier.size(80.dp), color = Color(0xFF00E676))
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = if (isLogin) "Вход в Robux Clicker" else "Регистрация на Сервере",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "⚠️ Робуксы в игре виртуальные и не начисляются в сам Roblox",
                    fontSize = 12.sp,
                    color = Color(0xFFFFD700),
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(16.dp))

                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it.trim() },
                    label = { Text("Придумай Никнейм", color = Color.LightGray) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF00E676),
                        unfocusedBorderColor = Color.Gray
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Пароль", color = Color.LightGray) },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF00E676),
                        unfocusedBorderColor = Color.Gray
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(24.dp))

                Button(
                    onClick = {
                        if (username.length < 3 || password.length < 3) {
                            Toast.makeText(context, "Минимум 3 символа!", Toast.LENGTH_SHORT).show()
                            return@Button
                        }
                        val savedPass = prefs.getString("user_$username", null)
                        if (isLogin) {
                            if (savedPass != null && savedPass == password) {
                                onLoginSuccess(username, false)
                            } else {
                                Toast.makeText(context, "Неверный ник или пароль!", Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            if (savedPass != null) {
                                Toast.makeText(context, "Этот ник уже занят!", Toast.LENGTH_SHORT).show()
                            } else {
                                prefs.edit().putString("user_$username", password).apply()
                                Toast.makeText(context, "Аккаунт создан! Бонус +50 R$", Toast.LENGTH_SHORT).show()
                                onLoginSuccess(username, true)
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E676)),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        text = if (isLogin) "ВОЙТИ В ИГРУ" else "СОЗДАТЬ АККАУНТ (+50 R$)",
                        color = Color.Black,
                        fontWeight = FontWeight.Bold
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))
                TextButton(onClick = { isLogin = !isLogin }) {
                    Text(
                        text = if (isLogin) "Нет аккаунта? Зарегистрироваться" else "Уже есть аккаунт? Войти",
                        color = Color(0xFF00E676)
                    )
                }
            }
        }
    }
}

// --- ЭКРАН 1: ГЛАВНЫЙ КЛИКЕР ---
@Composable
fun ClickerScreen(
    robux: Long,
    clickPower: Long,
    autoPower: Long,
    rebirths: Int,
    theme: GameTheme,
    onClick: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val scale = remember { Animatable(1f) }
    val floatingTexts = remember { mutableStateListOf<FloatingText>() }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .shadow(8.dp, RoundedCornerShape(24.dp)),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = theme.cardColor)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "ТВОЙ БАЛАНС",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = theme.textColor.copy(alpha = 0.6f)
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RobuxCoinCanvas(modifier = Modifier.size(36.dp), color = theme.primaryColor)
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = "${formatNum(robux)} R$",
                            fontSize = 38.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = theme.textColor
                        )
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        StatBadge("👆 Клик", "+${formatNum(clickPower)} R$", theme)
                        StatBadge("⚡ Авто", "+${formatNum(autoPower)} /сек", theme)
                        StatBadge("🔥 Ребитхи", "x${rebirths + 1}", theme)
                    }
                }
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(260.dp)
                    .scale(scale.value)
                    .pointerInput(clickPower) {
                        detectTapGestures(
                            onPress = { offset ->
                                scope.launch {
                                    scale.animateTo(0.88f, tween(50))
                                    tryAwaitRelease()
                                    scale.animateTo(1f, spring(dampingRatio = Spring.DampingRatioMediumBouncy))
                                }
                                onClick()
                                val id = System.currentTimeMillis() + Random.nextLong(1000)
                                floatingTexts.add(
                                    FloatingText(
                                        id = id,
                                        text = "+${formatNum(clickPower)} R$",
                                        x = offset.x - 40f,
                                        y = offset.y - 40f
                                    )
                                )
                                scope.launch {
                                    delay(750)
                                    floatingTexts.removeAll { it.id == id }
                                }
                            }
                        )
                    }
            ) {
                Box(
                    modifier = Modifier
                        .size(250.dp)
                        .clip(CircleShape)
                        .background(
                            Brush.radialGradient(
                                listOf(theme.primaryColor.copy(alpha = 0.4f), Color.Transparent)
                            )
                        )
                )
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(200.dp)
                        .shadow(20.dp, CircleShape, spotColor = theme.primaryColor)
                        .clip(CircleShape)
                        .background(
                            Brush.linearGradient(
                                listOf(theme.cardColor, theme.bgColor)
                            )
                        )
                        .border(5.dp, theme.primaryColor, CircleShape)
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        RobuxCoinCanvas(modifier = Modifier.size(90.dp), color = theme.primaryColor)
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "ЖМИ!",
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Black,
                            color = theme.textColor
                        )
                    }
                }

                floatingTexts.forEach { ft ->
                    FloatingTextAnim(ft = ft, color = theme.primaryColor)
                }
            }

            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = theme.cardColor.copy(alpha = 0.8f))
            ) {
                Text(
                    text = "🏆 Загляни во вкладку «Топ», чтобы увидеть рейтинг игроков на сервере!",
                    fontSize = 13.sp,
                    color = theme.textColor.copy(alpha = 0.8f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }
    }
}

@Composable
fun FloatingTextAnim(ft: FloatingText, color: Color) {
    val offsetY = remember { Animatable(ft.y) }
    val alpha = remember { Animatable(1f) }

    LaunchedEffect(ft.id) {
        launch { offsetY.animateTo(ft.y - 140f, tween(700)) }
        launch { alpha.animateTo(0f, tween(700)) }
    }

    Text(
        text = ft.text,
        fontSize = 22.sp,
        fontWeight = FontWeight.ExtraBold,
        color = color.copy(alpha = alpha.value),
        modifier = Modifier.offset { IntOffset(ft.x.roundToInt(), offsetY.value.roundToInt()) }
    )
}

@Composable
fun StatBadge(title: String, value: String, theme: GameTheme) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(theme.bgColor)
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(text = title, fontSize = 12.sp, color = theme.textColor.copy(alpha = 0.7f))
        Text(text = value, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = theme.primaryColor)
    }
}

@Composable
fun RobuxCoinCanvas(modifier: Modifier = Modifier, color: Color) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.5f, h * 0.05f)
            lineTo(w * 0.9f, h * 0.27f)
            lineTo(w * 0.9f, h * 0.73f)
            lineTo(w * 0.5f, h * 0.95f)
            lineTo(w * 0.1f, h * 0.73f)
            lineTo(w * 0.1f, h * 0.27f)
            close()
        }
        drawPath(path, color = color, style = Stroke(width = w * 0.12f))

        val innerPath = Path().apply {
            moveTo(w * 0.5f, h * 0.32f)
            lineTo(w * 0.68f, h * 0.42f)
            lineTo(w * 0.68f, h * 0.58f)
            lineTo(w * 0.5f, h * 0.68f)
            lineTo(w * 0.32f, h * 0.58f)
            lineTo(w * 0.32f, h * 0.42f)
            close()
        }
        drawPath(innerPath, color = color)
    }
}

// --- ЭКРАН 2: МАГАЗИН (52 ПРЕДМЕТА) ---
@Composable
fun ShopScreen(
    robux: Long,
    shopItems: List<ShopItem>,
    theme: GameTheme,
    multiplier: Int,
    onBuy: (Int) -> Unit
) {
    var selectedCategory by remember { mutableIntStateOf(0) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Магазин (52)",
                fontSize = 24.sp,
                fontWeight = FontWeight.ExtraBold,
                color = theme.textColor
            )
            Card(
                colors = CardDefaults.cardColors(containerColor = theme.cardColor),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(
                    text = "${formatNum(robux)} R$",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = theme.primaryColor,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(theme.cardColor)
                .padding(4.dp)
        ) {
            val tabs = listOf("👆 Сила Клика (26)", "⚡ Авто-Фермы (26)")
            tabs.forEachIndexed { index, title ->
                val isSelected = selectedCategory == index
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isSelected) theme.primaryColor else Color.Transparent)
                        .clickable { selectedCategory = index }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = title,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                        color = if (isSelected) Color.Black else theme.textColor
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val filteredIndexed = shopItems.mapIndexed { index, item -> index to item }
                .filter { (_, item) -> item.isAuto == (selectedCategory == 1) }

            items(filteredIndexed, key = { it.second.id }) { (originalIndex, item) ->
                val canAfford = robux >= item.currentCost
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = theme.cardColor),
                    elevation = CardDefaults.cardElevation(4.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(52.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(theme.bgColor),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(text = item.emoji, fontSize = 28.sp)
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = item.name,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = theme.textColor
                                )
                                Text(
                                    text = if (item.isAuto) "+${formatNum(item.basePower * multiplier)} R$ / сек"
                                    else "+${formatNum(item.basePower * multiplier)} R$ к клику",
                                    fontSize = 13.sp,
                                    color = theme.primaryColor,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Куплено: ${item.count} шт.",
                                    fontSize = 12.sp,
                                    color = theme.textColor.copy(alpha = 0.6f)
                                )
                            }
                        }

                        Button(
                            onClick = { onBuy(originalIndex) },
                            enabled = canAfford,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = theme.primaryColor,
                                disabledContainerColor = theme.bgColor
                            ),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = "${formatNum(item.currentCost)} R$",
                                fontWeight = FontWeight.ExtraBold,
                                color = if (canAfford) Color.Black else theme.textColor.copy(alpha = 0.4f)
                            )
                        }
                    }
                }
            }
        }
    }
}

// --- ЭКРАН 3: МАГАЗИН ТЕМ ---
@Composable
fun ThemesScreen(
    robux: Long,
    currentTheme: GameTheme,
    unlockedThemes: Set<String>,
    onSelectOrBuy: (GameTheme) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Text(
            text = "Оформление (Темы)",
            fontSize = 24.sp,
            fontWeight = FontWeight.ExtraBold,
            color = currentTheme.textColor
        )
        Text(
            text = "Покупай уникальные цветовые темы за Робуксы!",
            fontSize = 14.sp,
            color = currentTheme.textColor.copy(alpha = 0.7f)
        )
        Spacer(modifier = Modifier.height(16.dp))

        LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(gameThemes) { itemTheme ->
                val isUnlocked = unlockedThemes.contains(itemTheme.id)
                val isSelected = currentTheme.id == itemTheme.id

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(
                            width = if (isSelected) 3.dp else 1.dp,
                            color = if (isSelected) currentTheme.primaryColor else Color.Gray.copy(alpha = 0.3f),
                            shape = RoundedCornerShape(18.dp)
                        ),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = itemTheme.cardColor)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(itemTheme.bgColor)
                                    .border(3.dp, itemTheme.primaryColor, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(itemTheme.icon, fontSize = 22.sp)
                            }
                            Spacer(modifier = Modifier.width(14.dp))
                            Column {
                                Text(
                                    text = itemTheme.name,
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = itemTheme.textColor
                                )
                                Text(
                                    text = if (isUnlocked) "Разблокировано" else "Цена: ${formatNum(itemTheme.cost)} R$",
                                    fontSize = 13.sp,
                                    color = itemTheme.primaryColor
                                )
                            }
                        }

                        Button(
                            onClick = { onSelectOrBuy(itemTheme) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isSelected) Color.Gray else itemTheme.primaryColor
                            ),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = when {
                                    isSelected -> "Выбрана"
                                    isUnlocked -> "Выбрать"
                                    else -> "Купить"
                                },
                                color = Color.Black,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    }
}

// --- ЭКРАН 4: ПРОФИЛЬ, ПРОМОКОДЫ, РУЛЕТКА, ПЕРЕРОЖДЕНИЕ ---
@Composable
fun ProfileAndExtrasScreen(
    username: String,
    robux: Long,
    totalClicks: Long,
    rebirths: Int,
    theme: GameTheme,
    usedPromos: Set<String>,
    onAddRobux: (Long) -> Unit,
    onUsePromo: (String, Long) -> Unit,
    onRebirth: (Long) -> Unit,
    onLogout: () -> Unit
) {
    val context = LocalContext.current
    var promoInput by remember { mutableStateOf("") }
    var betInput by remember { mutableStateOf("100") }

    val promosMap = mapOf(
        "ROBLOX" to 250L,
        "FREE1000" to 1000L,
        "DOMINUS" to 5000L,
        "BUILDERMAN" to 25000L,
        "SECRET777" to 100000L
    )

    val rebirthCost = 100000L * (10.0.pow(rebirths.toDouble())).toLong()

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = theme.cardColor)
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(CircleShape)
                                    .background(theme.primaryColor),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = username.take(1).uppercase(),
                                    fontSize = 26.sp,
                                    fontWeight = FontWeight.Black,
                                    color = Color.Black
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = username,
                                    fontSize = 20.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = theme.textColor
                                )
                                Text(
                                    text = "Статус: ${if (rebirths > 0) "VIP Трейдер" else "Новичок"}",
                                    fontSize = 14.sp,
                                    color = theme.primaryColor
                                )
                            }
                        }
                        OutlinedButton(onClick = onLogout) {
                            Text("Выйти", color = theme.textColor)
                        }
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                    Text("Всего сделано кликов: $totalClicks", color = theme.textColor)
                    Text("Перерождений (Rebirths): $rebirths (Множитель дохода x${rebirths + 1})", color = theme.textColor)
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = theme.cardColor)
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Text(
                        text = "🔥 Система Перерождения (Rebirth)",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = theme.textColor
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Сбрось свои Робуксы и улучшения магазина, чтобы получить ВЕЧНЫЙ множитель ко всем доходам!",
                        fontSize = 13.sp,
                        color = theme.textColor.copy(alpha = 0.7f)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = { onRebirth(rebirthCost) },
                        enabled = robux >= rebirthCost,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = theme.primaryColor),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            text = "Сделать Rebirth за ${formatNum(rebirthCost)} R$",
                            color = Color.Black,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = theme.cardColor)
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Text(
                        text = "🎁 Секретные Промокоды",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = theme.textColor
                    )
                    Text(
                        text = "Доступные коды: ROBLOX, FREE1000, DOMINUS, BUILDERMAN",
                        fontSize = 12.sp,
                        color = theme.primaryColor
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = promoInput,
                            onValueChange = { promoInput = it.uppercase() },
                            placeholder = { Text("Введи код...", color = theme.textColor.copy(0.5f)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedTextColor = theme.textColor,
                                unfocusedTextColor = theme.textColor,
                                focusedBorderColor = theme.primaryColor
                            )
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Button(
                            onClick = {
                                val code = promoInput.trim().uppercase()
                                val reward = promosMap[code]
                                when {
                                    usedPromos.contains(code) -> {
                                        Toast.makeText(context, "Код уже использован!", Toast.LENGTH_SHORT).show()
                                    }
                                    reward != null -> {
                                        onUsePromo(code, reward)
                                        promoInput = ""
                                        Toast.makeText(context, "Успешно! +$reward R$", Toast.LENGTH_SHORT).show()
                                    }
                                    else -> {
                                        Toast.makeText(context, "Неверный промокод!", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = theme.primaryColor),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.height(54.dp)
                        ) {
                            Text("ОК", color = Color.Black, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = theme.cardColor)
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Text(
                        text = "🎰 Испытай Удачу (Казино Робуксов)",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = theme.textColor
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedTextField(
                        value = betInput,
                        onValueChange = { betInput = it.filter { ch -> ch.isDigit() } },
                        label = { Text("Сумма ставки R$", color = theme.textColor.copy(0.7f)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = theme.textColor,
                            unfocusedTextColor = theme.textColor,
                            focusedBorderColor = theme.primaryColor
                        )
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = {
                                val bet = betInput.toLongOrNull() ?: 0L
                                if (bet <= 0 || bet > robux) {
                                    Toast.makeText(context, "Некорректная ставка!", Toast.LENGTH_SHORT).show()
                                    return@Button
                                }
                                if (Random.nextBoolean()) {
                                    onAddRobux(bet)
                                    Toast.makeText(context, "🎉 ПОБЕДА! Ты выиграл +$bet R$!", Toast.LENGTH_SHORT).show()
                                } else {
                                    onAddRobux(-bet)
                                    Toast.makeText(context, "😢 Проигрыш... -$bet R$", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = theme.primaryColor),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("Шанс 50% (x2)", color = Color.Black, fontWeight = FontWeight.Bold)
                        }

                        Button(
                            onClick = {
                                val bet = betInput.toLongOrNull() ?: 0L
                                if (bet <= 0 || bet > robux) {
                                    Toast.makeText(context, "Некорректная ставка!", Toast.LENGTH_SHORT).show()
                                    return@Button
                                }
                                if (Random.nextInt(5) == 0) {
                                    val win = bet * 4
                                    onAddRobux(win)
                                    Toast.makeText(context, "💎 ДЖЕКПОТ x5! +$win R$!", Toast.LENGTH_LONG).show()
                                } else {
                                    onAddRobux(-bet)
                                    Toast.makeText(context, "😢 Проигрыш... -$bet R$", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFFD700)),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("Риск 20% (x5)", color = Color.Black, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}