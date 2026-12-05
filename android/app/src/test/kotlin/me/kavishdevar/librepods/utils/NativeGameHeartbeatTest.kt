package me.kavishdevar.librepods.utils

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Looper
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
class NativeGameHeartbeatTest {
    @Test fun aLostHeartbeatReplyRetriesWithoutRestoringTheHold() = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        val client = NativeGameTransportClient::class.java.getDeclaredConstructor(Context::class.java, String::class.java)
            .apply { isAccessible = true }.newInstance(app, "com.google.android.bluetooth")
        client.use {
            val rules = NativeGameTransportRules
            fun requests() = shadowOf(app).broadcastIntents.filter { it.action == rules.REQUEST }
            fun reply(request: Intent) {
                val intent = Intent(rules.REPLY)
                    .putExtra("version", rules.VERSION)
                    .putExtra("client", request.getStringExtra("client"))
                    .putExtra("request", request.getLongExtra("request", 0))
                    .putExtra("server", "bb26a770-6aaa-4eb2-8f6f-13abf92c218a")
                    .putExtra("status", rules.OK)
                    .putExtra("values", longArrayOf(1L))
                client.javaClass.getDeclaredMethod("accept", Intent::class.java)
                    .apply { isAccessible = true }.invoke(client, intent)
            }
            val handshake = async(start = CoroutineStart.UNDISPATCHED) { client.query() }
            reply(requests().single())
            assertEquals(rules.OK, handshake.await().status)

            val heartbeat = async(start = CoroutineStart.UNDISPATCHED) { client.heartbeat(42L) }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            yield()
            val polls = requests().drop(1)
            assertEquals(listOf(rules.POLL, rules.POLL), polls.map { it.getIntExtra("operation", -1) })
            assertEquals(listOf(42L, 42L), polls.map { it.getLongExtra("serial", 0) })
            reply(polls.last())
            assertEquals(rules.OK, heartbeat.await().status)
        }
    }

    @Test fun oldHoldCommandsNeverUseANewNativeServerNonce() = runBlocking<Unit> {
        val app = RuntimeEnvironment.getApplication()
        val client = NativeGameTransportClient::class.java.getDeclaredConstructor(Context::class.java, String::class.java)
            .apply { isAccessible = true }.newInstance(app, "com.google.android.bluetooth")
        val old = "bb26a770-6aaa-4eb2-8f6f-13abf92c218a"
        val replacement = "01234567-89ab-cdef-0123-456789abcdef"
        client.use {
            val rules = NativeGameTransportRules
            fun requests() = shadowOf(app).broadcastIntents.filter { it.action == rules.REQUEST }
            suspend fun handshake(nonce: String) {
                val query = async(start = CoroutineStart.UNDISPATCHED) { client.query() }
                val request = requests().last()
                val reply = Intent(rules.REPLY)
                    .putExtra("version", rules.VERSION)
                    .putExtra("client", request.getStringExtra("client"))
                    .putExtra("request", request.getLongExtra("request", 0))
                    .putExtra("server", nonce)
                    .putExtra("status", rules.OK)
                    .putExtra("values", longArrayOf(1L))
                client.javaClass.getDeclaredMethod("accept", Intent::class.java)
                    .apply { isAccessible = true }.invoke(client, reply)
                assertEquals(rules.OK, query.await().status)
            }
            handshake(old)
            handshake(replacement)
            val before = requests().size
            assertEquals(rules.STALE, client.heartbeat(42L, old).status)
            assertEquals(rules.STALE, client.cancelClock(42L, old).status)
            assertEquals(rules.STALE, client.restore(42L, old).status)
            assertEquals(before, requests().size)
        }
    }
}
