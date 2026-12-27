package com.influentcoder.expenses

import android.content.Intent
import com.influentcoder.expenses.mcp.BootReceiver
import com.influentcoder.expenses.mcp.McpService
import com.influentcoder.expenses.mcp.McpService.Status
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class ServiceTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun status() = (URL(McpService.URL).openConnection() as HttpURLConnection).responseCode

    @Test fun `serves only while running`() {
        val service = Robolectric.buildService(McpService::class.java).create().startCommand(0, 1)
        assertEquals(Status.Running, McpService.status.value)
        assertEquals(401, status())
        service.destroy()
        assertEquals(Status.Stopped, McpService.status.value)
        assertThrows(ConnectException::class.java) { status() }
    }

    @Test fun `reports a port that is taken`() {
        ServerSocket(McpService.PORT, 1, java.net.InetAddress.getByName("127.0.0.1")).use {
            Robolectric.buildService(McpService::class.java).create().startCommand(0, 1).destroy()
            assertTrue(McpService.status.value is Status.Failed)
        }
    }

    @Test fun `starts at boot only if enabled`() {
        val boot = Intent(Intent.ACTION_BOOT_COMPLETED)
        BootReceiver().onReceive(context, boot)
        assertNull(shadowOf(context).nextStartedService)
        context.app.prefs.setMcpEnabled(true)
        BootReceiver().onReceive(context, boot)
        assertEquals(McpService::class.java.name, shadowOf(context).nextStartedService.component!!.className)
    }
}
