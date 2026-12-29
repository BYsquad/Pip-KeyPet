package com.keypet.pip

import android.app.Application
import android.app.NotificationManager
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class UpdatesTest {
    @get:Rule val compose = createComposeRule()

    private fun start(
        version: String,
        transfer: (PipReleases.Asset, OutputStream, (Int) -> Unit) -> Unit = { _, _, _ -> },
    ): Updates {
        val app = ApplicationProvider.getApplicationContext<Application>()
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            InstrumentationRegistry.getInstrumentation().uiAutomation
                .grantRuntimePermission(app.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val model = compose.runOnIdle {
            Updates(app, load = {
                JSONArray("""[{"tag_name":"v9.0.0","assets":[
                    {"name":"keypet-c.bin","size":2048},
                    {"name":"Pip-Android-$version.apk","size":2048}]}]""")
            }, transfer = transfer)
        }
        val state = PanelState(config = JSONObject().put("ver", "1.0"))
        compose.setContent {
            LaunchedEffect(model.releases, model.checking) { model.offer(state) }
            UpdatePage(model, state)
        }
        compose.waitUntil(5000) { model.selected != null }
        return model
    }

    @Test fun fallbackUsesOnlyHashedAssetsFromOurRelease() {
        val hash = "sha256:" + "a".repeat(64)
        val catalog = PipReleases.publicReleases { url ->
            if (url.endsWith("/releases")) """<a href="/BYsquad/Pip-KeyPet/releases/tag/v1.1.3-rc.9">"""
            else """
                <li><a href="/BYsquad/Pip-KeyPet/releases/download/v1.1.3-rc.9/keypet-c.bin">$hash</li>
                <li><a href="/BYsquad/Pip-KeyPet/releases/download/v1.1.3-rc.9/keypet.bin"></li>
                <li><a href="/other/releases/download/v1.1.3-rc.9/Pip-Android-9.0.apk">$hash</li>
            """
        }
        val only = PipReleases.assets(catalog).single()
        assertEquals("keypet-c.bin", only.name)
        assertEquals(hash, only.digest)
    }

    @Test fun appFirstAndDefer() {
        val model = start("8.0")
        compose.onNodeWithText("Обновление приложения").assertIsDisplayed()
        compose.onNodeWithText("Отложить обновление").performClick()
        compose.runOnIdle {
            model.offer(PanelState(config = JSONObject().put("ver", "1.0")))
            assertNull(model.selected)
        }
    }

    @Test fun firmwareRequiresConnection() {
        val model = start("1.0")
        compose.onNodeWithText("Обновление Пипа").assertIsDisplayed()
        compose.onNodeWithText("Скачать обновление").performClick()
        compose.waitUntil(5000) { model.progress == 100 }
        compose.onNodeWithText("Установить на Пипа").assertIsNotEnabled()
    }

    @Test fun notificationCancelsDownload() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val manager = app.getSystemService(NotificationManager::class.java)
        val resume = CountDownLatch(1)
        val model = start("8.0") { _, _, report ->
            report(27)
            resume.await(10, TimeUnit.SECONDS)
            report(80)
        }
        fun notification() = manager.activeNotifications.firstOrNull {
            it.notification.channelId == "pip_download" && it.notification.extras.getInt("android.progress") == 27
        }?.notification
        try {
            compose.onNodeWithText("Скачать обновление").performClick()
            compose.waitUntil(5000) { notification() != null }
            notification()!!.actions.single().actionIntent.send()
            compose.waitUntil(5000) { model.selected == null && notification() == null }
        } finally {
            resume.countDown()
        }
        assertFalse(model.launchInstaller)
    }

    @Test fun cancelDownload() {
        val dir = File(ApplicationProvider.getApplicationContext<Application>().cacheDir, "updates")
        val existing = dir.listFiles().orEmpty().toSet()
        val resume = CountDownLatch(1)
        val model = start("8.0") { _, output, report ->
            output.write(ByteArray(1024))
            report(44)
            resume.await(10, TimeUnit.SECONDS)
            report(90)
        }
        try {
            compose.onNodeWithText("Скачать обновление").performClick()
            compose.waitUntil(5000) { model.progress == 44 }
            compose.onNodeWithText("Скачивание · 44%").assertIsDisplayed()
            assertTrue(dir.listFiles().orEmpty().any { it !in existing })
            compose.onNodeWithText("Отменить скачивание").performClick()
        } finally {
            resume.countDown()
        }
        compose.waitUntil(5000) { dir.listFiles().orEmpty().all { it in existing } }
        compose.runOnIdle {
            assertNull(model.selected)
            assertFalse(model.launchInstaller)
            assertNull(model.progress)
        }
    }
}
