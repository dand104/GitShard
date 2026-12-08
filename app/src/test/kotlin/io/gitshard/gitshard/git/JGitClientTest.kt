package io.gitshard.gitshard.git

import io.gitshard.gitshard.core.AppDispatchers
import io.gitshard.gitshard.core.AtomicFileWriter
import io.gitshard.gitshard.core.VaultPath
import io.gitshard.gitshard.git.jgit.CoroutineProgressMonitor
import io.gitshard.gitshard.git.jgit.JGitClient
import io.gitshard.gitshard.testutil.IsolatedJGitRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.ProgressMonitor
import org.eclipse.jgit.transport.URIish
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class JGitClientTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @get:Rule
    val isolatedJGit = IsolatedJGitRule()

    @Test
    fun `ignores atomic writer temp files via git info exclude idempotently even on pre-existing repos`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val client = JGitClient(AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))
        val repoDir = tempFolder.newFolder("exclude-vault")

        // Simulate a repo initialized before GitShard configured .git/info/exclude.
        Git.init().setDirectory(repoDir).setInitialBranch("main").call().close()

        File(repoDir, ".gitshard-in-flight.tmp").writeText("partial")
        File(repoDir, "Notes/.gitshard-nested.tmp").apply {
            parentFile?.mkdirs()
            writeText("partial nested")
        }
        AtomicFileWriter.writeText(File(repoDir, "Notes/Real.md"), "# Real\n")

        val commit1 = client.commitAllIfDirty(repoDir, "Commit real note only")
        assertTrue(commit1 is CommitResult.Committed)

        assertTrue(client.status(repoDir).isClean)
        val diff = client.diffPaths(repoDir, fromCommit = null, toCommit = (commit1 as CommitResult.Committed).commitId)
        assertEquals(setOf(VaultPath.of("Notes/Real.md")), diff)

        // Subsequent commit must not duplicate exclude entries.
        AtomicFileWriter.writeText(File(repoDir, "Notes/Second.md"), "# Second\n")
        assertTrue(client.commitAllIfDirty(repoDir, "Second commit") is CommitResult.Committed)

        val excludeLines = File(repoDir, ".git/info/exclude")
            .readLines()
            .map { it.trim() }
            .filter { it == AtomicFileWriter.TEMP_FILE_GLOB }
        assertEquals(1, excludeLines.size)
    }

    @Test
    fun `init commit delete and log work end to end`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val client = JGitClient(AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))
        val repoDir = tempFolder.newFolder("local-vault")

        client.init(repoDir)
        assertTrue(client.isGitRepository(repoDir))
        assertEquals(CommitResult.NothingToCommit, client.commitAllIfDirty(repoDir, "Empty"))

        val noteA = File(repoDir, "Notes/Alpha.md")
        val noteB = File(repoDir, "Notes/Beta.md")
        AtomicFileWriter.writeText(noteA, "# Alpha\n")
        AtomicFileWriter.writeText(noteB, "# Beta\n")

        val commit1 = client.commitAllIfDirty(repoDir, "Add initial notes")
        assertTrue(commit1 is CommitResult.Committed)
        assertTrue(client.status(repoDir).isClean)

        assertTrue(noteB.delete())
        val commit2 = client.commitAllIfDirty(repoDir, "Remove Beta")
        assertTrue(commit2 is CommitResult.Committed)
        assertTrue(client.status(repoDir).isClean)

        val commits = client.log(repoDir, limit = 10)
        assertEquals(2, commits.size)
        assertEquals("Remove Beta", commits[0].shortMessage)
        assertEquals("Add initial notes", commits[1].shortMessage)

        val diff = client.diffPaths(repoDir, commits[1].id, commits[0].id)
        assertEquals(setOf(VaultPath.of("Notes/Beta.md")), diff)
    }

    @Test
    fun `clone push pull fast-forward and merge conflict resolution flow`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val client = JGitClient(AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))

        val bareRemote = tempFolder.newFolder("remote.git")
        Git.init().setDirectory(bareRemote).setBare(true).setInitialBranch("main").call().close()
        val remoteUri = bareRemote.toURI().toString()

        val clientA = File(tempFolder.root, "vault-a")
        val clientB = File(tempFolder.root, "vault-b")

        client.clone(remoteUri, clientA)
        assertEquals("main", client.status(clientA).branch)
        AtomicFileWriter.writeText(File(clientA, "Home.md"), "# Home\nLine 1\n")
        assertTrue(client.commitAllIfDirty(clientA, "Init vault") is CommitResult.Committed)
        assertEquals(PushResult.Pushed, client.push(clientA))

        client.clone(remoteUri, clientB)

        AtomicFileWriter.writeText(File(clientA, "Daily/2026-11-23.md"), "# Today\n")
        assertTrue(client.commitAllIfDirty(clientA, "Add daily note") is CommitResult.Committed)
        assertEquals(PushResult.Pushed, client.push(clientA))

        val ffPull = client.pull(clientB)
        assertTrue(ffPull is PullResult.Merged)
        ffPull as PullResult.Merged
        assertEquals(setOf(VaultPath.of("Daily/2026-11-23.md")), ffPull.changedPaths)

        Git.open(clientB).use { git ->
            git.repository.config.setBoolean("commit", null, "gpgsign", true)
            git.repository.config.save()
        }
        AtomicFileWriter.writeText(File(clientA, "FromA.md"), "# A\n")
        client.commitAllIfDirty(clientA, "Add FromA")
        assertEquals(PushResult.Pushed, client.push(clientA))

        AtomicFileWriter.writeText(File(clientB, "FromB.md"), "# B\n")
        client.commitAllIfDirty(clientB, "Add FromB")

        val mergeAuthor = GitAuthor(name = "Alice", email = "alice@example.com")
        val cleanMergePull = client.pull(clientB, author = mergeAuthor)
        assertTrue(cleanMergePull is PullResult.Merged)
        cleanMergePull as PullResult.Merged
        assertEquals(setOf(VaultPath.of("FromA.md")), cleanMergePull.changedPaths)

        val latestCommit = client.log(clientB, limit = 1).single()
        assertEquals("Alice", latestCommit.authorName)
        assertEquals("alice@example.com", latestCommit.authorEmail)
        assertEquals(PushResult.Pushed, client.push(clientB))

        assertTrue(client.pull(clientA) is PullResult.Merged)

        AtomicFileWriter.writeText(File(clientA, "Home.md"), "# Home\nFrom A\n")
        client.commitAllIfDirty(clientA, "Edit from A")
        assertEquals(PushResult.Pushed, client.push(clientA))

        AtomicFileWriter.writeText(File(clientB, "Home.md"), "# Home\nFrom B\n")
        client.commitAllIfDirty(clientB, "Edit from B")

        val rejectedPush = client.push(clientB)
        assertTrue(rejectedPush is PushResult.RejectedNonFastForward)

        val conflictPull = client.pull(clientB)
        assertTrue(conflictPull is PullResult.Conflicts)
        conflictPull as PullResult.Conflicts
        assertEquals(setOf(VaultPath.of("Home.md")), conflictPull.paths)

        val conflictFiles = ConflictParser.loadFiles(clientB, conflictPull.paths)
        val conflictFile = conflictFiles.single()
        assertEquals(VaultPath.of("Home.md"), conflictFile.path)
        assertEquals(ConflictKind.CONTENT, conflictFile.kind)

        val resolvedText = ConflictParser.resolve(
            document = requireNotNull(conflictFile.document),
            choices = mapOf(0 to ConflictChoice.BothOursFirst),
        )
        assertEquals("# Home\nFrom B\nFrom A\n", resolvedText)

        AtomicFileWriter.writeText(File(clientB, "Home.md"), resolvedText)
        client.markResolved(clientB, VaultPath.of("Home.md"))

        val mergeCommit = client.commitAllIfDirty(clientB, "Resolve Home.md conflict")
        assertTrue(mergeCommit is CommitResult.Committed)
        assertEquals(PushResult.Pushed, client.push(clientB))
        assertTrue(client.status(clientB).isClean)
    }

    @Test
    fun `read-only operations do not mutate existing repository config`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val client = JGitClient(AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))
        val existingRepo = tempFolder.newFolder("external-repo")

        Git.init().setDirectory(existingRepo).setInitialBranch("main").call().use { git ->
            git.repository.config.setString("core", null, "autocrlf", "input")
            git.repository.config.save()
        }
        val configFile = File(existingRepo, ".git/config")
        val beforeConfig = configFile.readText()

        client.status(existingRepo)
        client.log(existingRepo)

        assertEquals(beforeConfig, configFile.readText())
    }

    @Test
    fun `pulls into unborn local branch after remote receives initial commit`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val client = JGitClient(AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))

        val bareRemote = tempFolder.newFolder("empty-remote.git")
        Git.init().setDirectory(bareRemote).setBare(true).setInitialBranch("main").call().close()
        val remoteUri = bareRemote.toURI().toString()

        val mobileClient = File(tempFolder.root, "mobile-empty")
        val desktopClient = File(tempFolder.root, "desktop")

        client.clone(remoteUri, mobileClient)
        client.clone(remoteUri, desktopClient)

        AtomicFileWriter.writeText(File(desktopClient, "Welcome.md"), "# Welcome\n")
        assertTrue(client.commitAllIfDirty(desktopClient, "Initial desktop commit") is CommitResult.Committed)
        assertEquals(PushResult.Pushed, client.push(desktopClient))

        val pullResult = client.pull(mobileClient)
        assertTrue(pullResult is PullResult.Merged)
        pullResult as PullResult.Merged
        assertEquals(setOf(VaultPath.of("Welcome.md")), pullResult.changedPaths)
        assertEquals("# Welcome\n", File(mobileClient, "Welcome.md").readText())
        assertTrue(client.status(mobileClient).isClean)
    }

    @Test
    fun `pushes and pulls using non-origin remote name`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val client = JGitClient(AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))

        val bareRemote = tempFolder.newFolder("custom-remote.git")
        Git.init().setDirectory(bareRemote).setBare(true).setInitialBranch("main").call().close()
        val remoteUri = bareRemote.toURI().toString()

        val localA = tempFolder.newFolder("local-a")
        client.init(localA, defaultBranch = "main")
        Git.open(localA).use { git ->
            git.remoteAdd().setName("vault").setUri(URIish(remoteUri)).call()
        }

        AtomicFileWriter.writeText(File(localA, "Notes.md"), "# Notes\n")
        assertTrue(client.commitAllIfDirty(localA, "First push to vault") is CommitResult.Committed)
        assertEquals(PushResult.Pushed, client.push(localA))

        val localB = tempFolder.newFolder("local-b")
        client.init(localB, defaultBranch = "main")
        Git.open(localB).use { git ->
            git.remoteAdd().setName("vault").setUri(URIish(remoteUri)).call()
        }

        val pullResult = client.pull(localB)
        assertTrue(pullResult is PullResult.Merged)
        pullResult as PullResult.Merged
        assertEquals(setOf(VaultPath.of("Notes.md")), pullResult.changedPaths)
        assertEquals("# Notes\n", File(localB, "Notes.md").readText())
    }

    @Test
    fun `commitAllIfDirty auto-stages cleaned two-sided text conflicts and skips binary or missing files`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val client = JGitClient(AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))

        val bareRemote = tempFolder.newFolder("auto-resolve-remote.git")
        Git.init().setDirectory(bareRemote).setBare(true).setInitialBranch("main").call().close()
        val remoteUri = bareRemote.toURI().toString()

        val clientA = File(tempFolder.root, "ar-a")
        val clientB = File(tempFolder.root, "ar-b")
        client.clone(remoteUri, clientA)

        AtomicFileWriter.writeText(File(clientA, "A.md"), "# A\nbase\n")
        AtomicFileWriter.writeText(File(clientA, "B.md"), "# B\nbase\n")
        File(clientA, "img.png").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x00, 0x01))
        client.commitAllIfDirty(clientA, "Base")
        assertEquals(PushResult.Pushed, client.push(clientA))

        client.clone(remoteUri, clientB)

        AtomicFileWriter.writeText(File(clientA, "A.md"), "# A\nremote\n")
        AtomicFileWriter.writeText(File(clientA, "B.md"), "# B\nremote\n")
        File(clientA, "img.png").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x00, 0x02))
        client.commitAllIfDirty(clientA, "Remote edits")
        assertEquals(PushResult.Pushed, client.push(clientA))

        AtomicFileWriter.writeText(File(clientB, "A.md"), "# A\nlocal\n")
        AtomicFileWriter.writeText(File(clientB, "B.md"), "# B\nlocal\n")
        File(clientB, "img.png").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x00, 0x03))
        client.commitAllIfDirty(clientB, "Local edits")

        assertTrue(client.pull(clientB) is PullResult.Conflicts)

        // Overwrite A.md with exact local HEAD text (no markers); B.md still has markers, img.png is binary.
        AtomicFileWriter.writeText(File(clientB, "A.md"), "# A\nlocal\n")
        val partial = client.commitAllIfDirty(clientB, "Attempt merge")
        assertTrue(partial is CommitResult.HasConflicts)
        partial as CommitResult.HasConflicts
        assertFalse(VaultPath.of("A.md") in partial.paths)
        assertTrue(VaultPath.of("B.md") in partial.paths)
        assertTrue(VaultPath.of("img.png") in partial.paths)

        // Deleting B.md from disk without markResolved(deleted = true) must stay unresolved.
        assertTrue(File(clientB, "B.md").delete())
        val afterDelete = client.commitAllIfDirty(clientB, "Attempt after delete")
        assertTrue(afterDelete is CommitResult.HasConflicts)
        assertTrue(VaultPath.of("B.md") in (afterDelete as CommitResult.HasConflicts).paths)

        AtomicFileWriter.writeText(File(clientB, "B.md"), "# B\nlocal\n")
        client.markResolved(clientB, VaultPath.of("img.png"))

        val merged = client.commitAllIfDirty(clientB, "Complete merge")
        assertTrue(merged is CommitResult.Committed)
        assertTrue(client.status(clientB).isClean)
        assertEquals(PushResult.Pushed, client.push(clientB))
    }

    @Test
    fun `commitAllIfDirty does not auto-resolve modify-delete or delete-modify conflicts`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val client = JGitClient(AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))

        val bareRemote = tempFolder.newFolder("moddel-remote.git")
        Git.init().setDirectory(bareRemote).setBare(true).setInitialBranch("main").call().close()
        val remoteUri = bareRemote.toURI().toString()

        val clientA = File(tempFolder.root, "md-a")
        val clientB = File(tempFolder.root, "md-b")
        client.clone(remoteUri, clientA)

        AtomicFileWriter.writeText(File(clientA, "ModDel.md"), "# ModDel\nbase\n")
        AtomicFileWriter.writeText(File(clientA, "DelMod.md"), "# DelMod\nbase\n")
        client.commitAllIfDirty(clientA, "Base")
        assertEquals(PushResult.Pushed, client.push(clientA))

        client.clone(remoteUri, clientB)

        // Remote deletes ModDel.md and edits DelMod.md.
        assertTrue(File(clientA, "ModDel.md").delete())
        AtomicFileWriter.writeText(File(clientA, "DelMod.md"), "# DelMod\nremote edit\n")
        client.commitAllIfDirty(clientA, "Remote delete + edit")
        assertEquals(PushResult.Pushed, client.push(clientA))

        // Local edits ModDel.md and deletes DelMod.md.
        AtomicFileWriter.writeText(File(clientB, "ModDel.md"), "# ModDel\nlocal edit\n")
        assertTrue(File(clientB, "DelMod.md").delete())
        client.commitAllIfDirty(clientB, "Local edit + delete")

        val pull = client.pull(clientB)
        assertTrue(pull is PullResult.Conflicts)

        // Both files exist cleanly on disk with zero conflict markers, yet neither is a two-sided conflict.
        assertFalse(ConflictParser.hasConflictMarkers(File(clientB, "ModDel.md").readText()))
        assertFalse(ConflictParser.hasConflictMarkers(File(clientB, "DelMod.md").readText()))

        val blocked = client.commitAllIfDirty(clientB, "Must not silently drop deletions")
        assertEquals(
            CommitResult.HasConflicts(setOf(VaultPath.of("ModDel.md"), VaultPath.of("DelMod.md"))),
            blocked,
        )

        // Explicit resolution finishes the merge cleanly.
        client.markResolved(clientB, VaultPath.of("ModDel.md"), deleted = true)
        client.markResolved(clientB, VaultPath.of("DelMod.md"), deleted = false)
        val resolved = client.commitAllIfDirty(clientB, "Explicitly resolved")
        assertTrue(resolved is CommitResult.Committed)
        assertFalse(File(clientB, "ModDel.md").exists())
        assertEquals("# DelMod\nremote edit\n", File(clientB, "DelMod.md").readText())
    }

    @Test
    fun `credentials toString masks tokens passwords and private keys`() {
        val tokenStr = GitCredentials.HttpsToken(token = "ghp_super_secret", username = "alice").toString()
        assertFalse(tokenStr.contains("ghp_super_secret"))
        assertTrue(tokenStr.contains("alice"))

        val passStr = GitCredentials.HttpsPassword(username = "bob", password = "my_password").toString()
        assertFalse(passStr.contains("my_password"))
        assertTrue(passStr.contains("bob"))

        val sshStr = GitCredentials.SshKey(privateKeyPem = "PRIVATE_KEY_BODY", passphrase = "pass").toString()
        assertFalse(sshStr.contains("PRIVATE_KEY_BODY"))
        assertFalse(sshStr.contains("pass"))
        assertTrue(sshStr.contains("hasPassphrase=true"))
    }

    @Test
    fun `generates informative default commit messages when message is omitted`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val client = JGitClient(AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))
        val repoDir = tempFolder.newFolder("auto-msg-vault")
        client.init(repoDir)

        AtomicFileWriter.writeText(File(repoDir, "Daily/2026-12-08.md"), "# Daily\n")
        assertTrue(client.commitAllIfDirty(repoDir) is CommitResult.Committed)

        AtomicFileWriter.writeText(File(repoDir, "Daily/2026-12-08.md"), "# Daily updated\n")
        AtomicFileWriter.writeText(File(repoDir, "Home.md"), "# Home\n")
        assertTrue(client.commitAllIfDirty(repoDir, message = "   ") is CommitResult.Committed)

        listOf("A.md", "B.md", "C.md", "D.md").forEach { name ->
            AtomicFileWriter.writeText(File(repoDir, name), "# $name\n")
        }
        assertTrue(client.commitAllIfDirty(repoDir) is CommitResult.Committed)

        val messages = client.log(repoDir, limit = 3).map { it.shortMessage }
        assertEquals(listOf("Add 4 notes", "Update 2026-12-08.md, Home.md", "Add 2026-12-08.md"), messages)
    }

    @Test
    fun `reports aheadCount for unpushed commits including empty remote and zero for local-only repo`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val client = JGitClient(AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))

        val localOnly = tempFolder.newFolder("ahead-local-only")
        client.init(localOnly)
        AtomicFileWriter.writeText(File(localOnly, "Note.md"), "# Local\n")
        client.commitAllIfDirty(localOnly)
        assertEquals(0, client.status(localOnly).aheadCount)

        val bareRemote = tempFolder.newFolder("ahead-remote.git")
        Git.init().setDirectory(bareRemote).setBare(true).setInitialBranch("main").call().close()
        val cloned = File(tempFolder.root, "ahead-clone")
        client.clone(bareRemote.toURI().toString(), cloned)
        assertEquals(0, client.status(cloned).aheadCount)

        AtomicFileWriter.writeText(File(cloned, "One.md"), "# One\n")
        client.commitAllIfDirty(cloned)
        assertEquals(1, client.status(cloned).aheadCount)
        assertTrue(client.status(cloned).hasPendingSync)

        assertEquals(PushResult.Pushed, client.push(cloned))
        assertEquals(0, client.status(cloned).aheadCount)
        assertFalse(client.status(cloned).hasPendingSync)
    }

    @Test
    fun `cancelling coroutine aborts active JGit clone before checkout completes`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val seedClient = JGitClient(AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher))
        val bareRemote = tempFolder.newFolder("cancel-remote.git")
        Git.init().setDirectory(bareRemote).setBare(true).setInitialBranch("main").call().close()
        val remoteUri = bareRemote.toURI().toString()

        val seedDir = File(tempFolder.root, "cancel-seed")
        seedClient.clone(remoteUri, seedDir)
        AtomicFileWriter.writeText(File(seedDir, "One.md"), "# One\n")
        AtomicFileWriter.writeText(File(seedDir, "Two.md"), "# Two\n")
        seedClient.commitAllIfDirty(seedDir, "Seed")
        assertEquals(PushResult.Pushed, seedClient.push(seedDir))

        val cloneDir = File(tempFolder.root, "cancelled-clone")
        val monitorInvoked = AtomicBoolean(false)
        lateinit var cloneJob: Job
        val cancellableClient = JGitClient(
            dispatchers = AppDispatchers(io = dispatcher, default = dispatcher, main = dispatcher),
            progressMonitorFactory = { ctx ->
                val delegate = CoroutineProgressMonitor(ctx)
                object : ProgressMonitor by delegate {
                    override fun beginTask(title: String?, totalWork: Int) {
                        monitorInvoked.set(true)
                        cloneJob.cancel()
                        delegate.beginTask(title, totalWork)
                    }
                }
            },
        )

        var caught: Throwable? = null
        cloneJob = launch {
            try {
                cancellableClient.clone(remoteUri, cloneDir)
            } catch (e: Throwable) {
                caught = e
                throw e
            }
        }
        cloneJob.join()

        assertTrue(monitorInvoked.get())
        assertTrue(caught is CancellationException)
        assertFalse(File(cloneDir, "One.md").exists())
        assertFalse(File(cloneDir, "Two.md").exists())
    }
}
