package com.drdisagree.teledrive.core.rootbackup

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Process
import com.topjohnwu.superuser.ipc.RootService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Binds to the root process through libsu. Binding is scoped to each operation so a stale
 * binder is never treated as proof that root access is still available.
 */
class RootBackupRootServiceClient(context: Context) {
    private val appContext = context.applicationContext

    suspend fun checkRootAccess(): RootAccessState = try {
        withBoundService { service ->
            val rootState = withContext(Dispatchers.IO) {
                service.isRootProcess() && service.getEffectiveUid() == Process.ROOT_UID
            }
            if (rootState) RootAccessState.Available
            else RootAccessState.PermissionDenied
        }
    } catch (error: CancellationException) {
        // Preserve structured-concurrency cancellation instead of reporting it as a root error.
        throw error
    } catch (error: SecurityException) {
        RootAccessState.PermissionDenied
    } catch (error: Throwable) {
        RootAccessState.Error(error.message ?: "Unable to connect to the root service.")
    }

    suspend fun getAvailableAppDataRoots(packageName: String, userId: Int): List<String> {
        require(PACKAGE_NAME.matches(packageName)) { "Invalid Android package name." }
        require(userId >= 0) { "Android user ID cannot be negative." }
        return withBoundService { service ->
            withContext(Dispatchers.IO) {
                service.getAvailableAppDataRoots(packageName, userId)
            }
        }
    }

    private suspend fun <T> withBoundService(block: suspend (IRootBackupService) -> T): T {
        val bound = bind()
        return try {
            block(bound.service)
        } finally {
            withContext(Dispatchers.Main.immediate) {
                if (bound.released.compareAndSet(false, true)) {
                    runCatching { RootService.unbind(bound.connection) }
                }
            }
        }
    }

    private suspend fun bind(): BoundService = withContext(Dispatchers.Main.immediate) {
        withTimeout(BIND_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val released = AtomicBoolean(false)
                lateinit var connection: ServiceConnection
                connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                        if (!continuation.isActive) {
                            release()
                            return
                        }
                        val service = IRootBackupService.Stub.asInterface(binder)
                        continuation.resume(BoundService(service, connection, released))
                    }

                    override fun onServiceDisconnected(name: ComponentName) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(
                                IllegalStateException("Root service disconnected.")
                            )
                        }
                        release()
                    }

                    override fun onBindingDied(name: ComponentName) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(
                                IllegalStateException("Root service binding died.")
                            )
                        }
                        release()
                    }

                    override fun onNullBinding(name: ComponentName) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(
                                IllegalStateException("Root service returned a null binding.")
                            )
                        }
                        release()
                    }

                    private fun release() {
                        if (released.compareAndSet(false, true)) {
                            runCatching { RootService.unbind(connection) }
                        }
                    }
                }

                continuation.invokeOnCancellation {
                    if (released.compareAndSet(false, true)) {
                        runCatching { RootService.unbind(connection) }
                    }
                }

                try {
                    RootService.bind(
                        Intent(appContext, RootBackupRootService::class.java),
                        connection
                    )
                } catch (error: Throwable) {
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
        }
    }

    private data class BoundService(
        val service: IRootBackupService,
        val connection: ServiceConnection,
        val released: AtomicBoolean
    )

    private companion object {
        const val BIND_TIMEOUT_MS = 20_000L
        val PACKAGE_NAME = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")
    }
}
