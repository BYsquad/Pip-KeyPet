package com.keypet.pip

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class RustPanelTest {
    @get:Rule val compose = createComposeRule()
    private val snapshot = mutableStateOf(JSONObject())
    private val sent = mutableListOf<JSONObject>()

    private fun start(fixture: JSONObject = JSONObject(), dark: Boolean = false) {
        snapshot.value = fixture
        compose.setContent { RustPanel(snapshot.value, dark, { sent.add(it) }, Modifier.fillMaxSize()) }
    }

    private fun fixture() = JSONObject("""
        {"appTheme":"system","appVersion":"1.2.0","linked":true,"paired":true,"phoneReady":true,
        "config":{"ver":"1.2.0","feat":[1,1,1,1,1,1,1],"theme":1,"bright":80,"eco":0,"tapwake":0,"locksound":0,"power":30,"privacy":1,
        "first":"Пип","last":"","org":"","links":[["","",""],["","",""],["","",""],["","",""]]},
        "telemetry":{"bat":70,"feat":127,"n":[0.5,0.5,0.5,0.5,0.5]},"moods":[[0,"neutral"],[1,"happy"]],
        "tune":{"urges":[[0,0.1]]},"knobs":[["hyst",0.05,0.0,0.3]],"hasCsv":true,
        "history":["1 0 1 2 3 4 5 0 50 0 0","2 0 6 7 8 9 10 0 40 0 0"],
        "releases":[{"tag_name":"v1.2.1","body":"Описание APK","assets":[{"name":"Pip-Android-1.2.1.apk"}]},
          {"tag_name":"v1.2.2","prerelease":true,"body":"Описание прошивки","assets":[{"name":"keypet-c.bin"}]}]}
    """.trimIndent())

    private fun tab(page: String) = compose.onNodeWithTag("tab-$page").performClick()
    private fun back() = compose.onNodeWithTag("panel-back").performClick()

    private fun row(label: String): SemanticsNodeInteraction {
        val target = hasText(label, substring = false) and hasClickAction()
        compose.onNodeWithTag("panel-page").performScrollToNode(target)
        return compose.onNode(target)
    }

    private fun click(label: String) { row(label).performClick() }

    private fun dialogClick(label: String) {
        compose.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
    }

    private fun choose(label: String, option: String) {
        click(label)
        compose.onNodeWithTag("option-$option").performScrollTo().performClick()
    }

    private fun readLast(action: String): JSONObject {
        compose.waitForIdle()
        val json = sent.last()
        assertEquals(action, json.getString("action"))
        return json
    }

    private fun field(label: String) = (hasText(label) and hasSetTextAction()).let { matcher ->
        compose.onNodeWithTag("panel-page").performScrollToNode(matcher)
        compose.onNode(matcher)
    }

    private fun switch(label: String): SemanticsNodeInteraction {
        val target = hasContentDescription(label)
        compose.onNodeWithTag("panel-page").performScrollToNode(target)
        return compose.onNode(target)
    }

    @Test fun connectionAndGames() {
        start(JSONObject("""{"devices":["AA:BB:CC:DD:EE:FF"]}"""))
        click("Найти Пипа")
        readLast("scan")
        click("Pip · DD:EE:FF")
        assertEquals("AA:BB:CC:DD:EE:FF", readLast("connect").getString("address"))
        compose.runOnIdle { snapshot.value = fixture() }
        click("Отключить")
        readLast("disconnect")
        click("Игры")
        click("Открыть: Фруктовая рулетка")
        assertEquals("fruit", readLast("openGame").getString("id"))
        click("Открыть: Красное / чёрное")
        assertEquals("wheel", readLast("openGame").getString("id"))
        back()
        click("Экран и питание")
        back()
    }

    @Test fun allPersistedPanelActions() {
        start(fixture(), dark = true)
        tab("settings")
        for ((key, label) in listOf("light" to "Светлая", "dark" to "Тёмная", "system" to "Системная")) {
            choose("Тема приложения", label)
            assertEquals(key, readLast("theme").getString("mode"))
        }
        click("Экран и питание")
        choose("Оформление экрана", "Диагностика")
        val slider = hasContentDescription("Яркость")
        compose.onNodeWithTag("panel-page").performScrollToNode(slider)
        compose.onNode(slider).performSemanticsAction(SemanticsActions.SetProgress) { it(60f) }
        click("Сохранить экран")
        assertEquals(60, readLast("display").getInt("bright"))
        assertEquals(3, readLast("display").getInt("theme"))
        choose("Оформление экрана", "Приборка")
        click("Сохранить экран")
        assertEquals(1, readLast("display").getInt("theme"))
        for ((seconds, label) in listOf(15 to "15 секунд", 30 to "30 секунд", 60 to "1 минута",
            120 to "2 минуты", 300 to "5 минут", 0 to "Никогда")) {
            choose("Автоматический сон", label)
            assertEquals(seconds, readLast("power").getInt("power"))
        }
        switch("Энергосбережение").performClick()
        assertTrue(readLast("eco").getBoolean("value"))
        switch("Отключить автопробуждение").performClick()
        assertTrue(readLast("tapwake").getBoolean("value"))
        switch("Звук уведомлений при блокировке").performClick()
        assertTrue(readLast("locksound").getBoolean("value"))
        back()
        click("Звук и реакции")
        for ((i, label) in listOf(3 to "Звук", 0 to "Реакция на тряску", 1 to "Реакция на дыхание",
            6 to "Реакция на громкие звуки", 2 to "Сон экраном вниз", 4 to "Зарядка кормит Пипа")) {
            switch(label).performClick()
            val payload = readLast("feature")
            assertFalse(payload.getBoolean("value"))
            assertEquals(i, payload.getInt("index"))
        }
        back()
        click("Профиль и Quick QR")
        field("Имя").performTextReplacement("Тест")
        click("Сохранить бейдж")
        assertEquals("Тест", readLast("badge").getJSONArray("values").getString(0))
        for (i in 0..3) {
            val matcher = hasText("Сохранить ссылку") and hasClickAction() and hasAnyAncestor(hasTestTag("section-Quick QR · ${i+1}"))
            compose.onNodeWithTag("panel-page").performScrollToNode(matcher)
            compose.onNode(matcher).performClick()
            assertEquals(i, readLast("link").getInt("index"))
        }
    }

    @Test fun phoneAndCamera() {
        start(fixture())
        tab("phone")
        click("Доступ к уведомлениям")
        readLast("notificationAccess")
        for ((mode, label) in listOf(0 to "Показывать сразу", 1 to "Скрывать до открытия", 2 to "Не показывать")) {
            choose("Текст уведомлений на Пипе", label)
            assertEquals(mode, readLast("privacy").getInt("value"))
        }
        click("Разрешить запись с Пипа")
        readLast("armRecorder")
        compose.runOnIdle { snapshot.value = fixture().put("recorder", 1) }
        click("Выключить диктофон")
        readLast("disarmRecorder")
        click("Открыть камеру")
        readLast("camera")
        compose.runOnIdle { snapshot.value = fixture().put("camera", JSONObject("""{"canFlip":true,"canCapture":true}""")) }
        click("Снять")
        readLast("capture")
        click("Сменить камеру")
        readLast("flipCamera")
        click("Закрыть камеру")
        readLast("closeCamera")
        back()
        readLast("closeCamera")
    }

    @Test fun updatesPushAndGuide() {
        start(fixture())
        tab("more")
        click("Обновления")
        click("Проверить обновления")
        readLast("checkUpdates")
        click("v1.2.1")
        click("Скачать APK 1.2.1")
        assertEquals("Pip-Android-1.2.1.apk", readLast("downloadUpdate").getString("asset"))
        click("v1.2.2 · предварительная")
        click("Установить v1.2.2")
        dialogClick("Отмена")
        readLast("downloadUpdate")
        click("Установить v1.2.2")
        dialogClick("Установить v1.2.2")
        assertEquals("keypet-c.bin", readLast("installFirmware").getString("asset"))
        back()
        click("Push от USB-шлюза")
        row("Включить push").assertIsNotEnabled()
        field("HTTPS-адрес панели").performTextInput("https://example.test")
        field("Ключ USB-шлюза").performTextInput("test-key")
        click("Включить push")
        assertEquals("test-key", readLast("enablePush").getString("secret"))
        compose.runOnIdle { snapshot.value = fixture().put("pushEnabled", true) }
        click("Отправить тест")
        readLast("testPush")
        click("Выключить push")
        readLast("disablePush")
        back()
        click("Как пользоваться")
        click("Кнопки и жесты")
        compose.onNodeWithText("Верхняя кнопка").assertExists()
        click("Кнопки и жесты")
        for (name in listOf("Уход за Пипом", "Бейдж и Quick QR", "Подключение телефона и уведомления",
            "Музыка и камера", "Таймер, инструменты и игры", "Сон, заряд и потребности",
            "Повседневные и приятные эмоции", "Реакции на события", "Раздражение, обида и недоверие", "Редкие выражения")) {
            click(name)
            click(name)
        }
    }

    @Test fun diagnosticsAndConfirmation() {
        start(fixture())
        tab("more")
        repeat(7) { click("Версия приложения 1.2.0") }
        readLast("loadDiagnostics")
        click("Прочитать журнал")
        readLast("loadBattery")
        click("Сохранить CSV")
        readLast("exportCsv")
        click("Очистить журнал")
        dialogClick("Отмена")
        readLast("exportCsv")
        click("Очистить журнал")
        dialogClick("Очистить журнал")
        readLast("clearBattery")
        click("Обновить данные диагностики")
        readLast("loadDiagnostics")
        click("Загрузить историю")
        readLast("loadHistory")
        choose("Эмоция", "happy")
        click("Вызвать эмоцию на 3 секунды")
        assertEquals("react 1 3", readLast("diagnostic").getString("command"))
        click("Список эмоций")
        click("neutral")
        assertEquals("mood 0", readLast("diagnostic").getString("command"))
        choose("Действие при выборе", "Добавить в показ")
        val happy = hasTestTag("button-happy")
        compose.onNodeWithTag("panel-page").performScrollToNode(happy)
        compose.onNode(happy).performClick()
        click("Показать выбранные")
        assertEquals("demo 3 1", readLast("diagnostic").getString("command"))
        choose("Открыть на Пипе", "Кубик")
        assertEquals("open dice", readLast("diagnostic").getString("command"))
        for ((label, command) in listOf(
            "Каркас глаз" to "dev 1", "Убрать каркас" to "dev 0", "Автоматический режим" to "auto",
            "Показать все" to "demo 3", "Остановить показ" to "demo 0", "Знакомство" to "meet",
            "Покормить" to "feed", "Поиграть" to "play", "Усыпить" to "sleep", "Разбудить" to "wake",
            "Редкая карточка" to "rare", "Победа" to "game 0", "Проигрыш" to "game 1", "Рекорд" to "game 2",
            "Верхняя кнопка" to "btn 0", "Нижняя кнопка" to "btn 1", "На главный экран" to "home")) {
            click(label)
            assertEquals(command, readLast("diagnostic").getString("command"))
        }
        click("Показать регулировки")
        compose.onNodeWithContentDescription("Еда").assertExists()
    }
}
