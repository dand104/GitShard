package io.gitshard.gitshard.git.jgit

import io.gitshard.gitshard.git.GitCredentials
import kotlinx.coroutines.isActive
import org.eclipse.jgit.api.TransportCommand
import org.eclipse.jgit.lib.EmptyProgressMonitor
import org.eclipse.jgit.lib.ProgressMonitor
import org.eclipse.jgit.transport.CredentialsProvider
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider
import kotlin.coroutines.CoroutineContext

internal class CoroutineProgressMonitor(
    private val context: CoroutineContext,
) : EmptyProgressMonitor() {
    override fun isCancelled(): Boolean =
        !context.isActive || Thread.currentThread().isInterrupted
}

internal object JGitAuth {

    fun progressMonitor(context: CoroutineContext): ProgressMonitor =
        CoroutineProgressMonitor(context)

    fun toCredentialsProvider(credentials: GitCredentials): CredentialsProvider? = when (credentials) {
        GitCredentials.None -> null
        is GitCredentials.HttpsToken -> UsernamePasswordCredentialsProvider(
            credentials.username,
            credentials.token,
        )
        is GitCredentials.HttpsPassword -> UsernamePasswordCredentialsProvider(
            credentials.username,
            credentials.password,
        )
        is GitCredentials.SshKey -> throw UnsupportedOperationException(
            "SSH transport is not configured.",
        )
    }

    fun <C : TransportCommand<C, *>> C.applyTransportConfig(
        credentials: GitCredentials,
        timeoutSeconds: Int = JGitConfig.NETWORK_TIMEOUT_SECONDS,
    ): C {
        setTimeout(timeoutSeconds)
        toCredentialsProvider(credentials)?.let(::setCredentialsProvider)
        return this
    }
}
