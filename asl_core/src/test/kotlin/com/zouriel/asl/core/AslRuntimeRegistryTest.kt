package com.zouriel.asl.core

import android.content.Intent
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AslRuntimeRegistryTest {
    @Test fun acceptsTheSameInstanceTwiceAndRejectsAnother() {
        val config = config()
        AslRuntimeRegistry.register(config)
        AslRuntimeRegistry.register(config)
        assertSame(config, AslRuntimeRegistry.config)

        try {
            AslRuntimeRegistry.register(config())
            throw AssertionError("accepted a different configuration")
        } catch (error: IllegalStateException) {
            assertTrue(error.message.orEmpty().contains("Application.onCreate"))
        }
    }

    private fun config() = AslConfig(
        hostPackageName = "test.host",
        rootfsDirName = "test-rootfs",
        installMarkerName = ".installed",
        loginProgram = "/usr/local/libexec/login",
        installCheckPaths = listOf("usr/bin/test-shell"),
        execProgram = "/usr/local/libexec/exec",
        runtimeStateDir = "var/runtime",
        packageRepoUrl = null,
        keepAlivePrefsName = "test_keepalive",
        notification = KeepAliveNotificationConfig(
            channelId = "test", channelName = "Test", channelDescription = "Test notification",
            notificationId = 1, title = { "" }, text = { "" }, wakeActionLabel = { "" },
            specialUseSubtype = "test", smallIconResId = 0, launchIntent = { Intent() },
        ),
    )
}
