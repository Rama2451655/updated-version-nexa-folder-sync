package com.triovision.foldersync

import android.content.ContentResolver
import android.net.Uri
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class Uploader(
    private val resolver: ContentResolver,
    private val graph: GraphClient,
    private val skipExisting: Boolean
) {
    class FileItem(val uri: Uri, val size: Long, val relRemote: String)
    class Plan(val target: RemoteTarget, val files: List<FileItem>, val dirs: Set<String>, val totalBytes: Long)

    companion object {
        private const val TINY_WORKERS = 16
        private const val MEDIUM_WORKERS = 6
        private const val LARGE_WORKERS = 3
    }

    @Volatile var stage: String = ""
    val scanned = AtomicInteger()
    val doneBytes = AtomicLong()
    val doneFiles = AtomicInteger()
    val failed = AtomicInteger()
    val verifiedFiles = AtomicInteger()
    val skipped = AtomicInteger()
    val logs = ConcurrentLinkedQueue<String>()

    private val files = ConcurrentLinkedQueue<FileItem>()
    private val seen: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val dirs: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val remoteSizes = ConcurrentHashMap<String, Long>()
    private val scanGate = Semaphore(16)

    suspend fun scan(sels: List<Sel>, rawDest: String): Plan = withContext(Dispatchers.IO) {
        stage = "Resolving destination…"
        val target = graph.resolveTarget(rawDest)

        stage = "Scanning folders…"
        val destLastSegment = target.displayLabel.substringAfterLast('/', "")
        coroutineScope {
            for (s in sels) {
                val cleanName = sanitizeName(s.name)
                val relRoot = if (destLastSegment.equals(cleanName, ignoreCase = true)) {
                    ""
                } else {
                    cleanName
                }
                if (s.tree == "file") {
                    launch { walkFile(File(s.docId), relRoot) }
                } else {
                    val tree = Uri.parse(s.tree)
                    launch { walk(tree, s.docId, relRoot) }
                }
            }
        }
        val list = files.toList()
        Plan(target, list, HashSet(dirs), list.sumOf { it.size })
    }

    private suspend fun walk(tree: Uri, docId: String, relDir: String) {
        if (relDir.isNotEmpty()) dirs.add(relDir)
        val children = try {
            scanGate.withPermit { LocalFs.list(resolver, tree, docId) }
        } catch (e: java.io.IOException) {
            failed.incrementAndGet()
            logs.add("FAILED to read folder $relDir: ${e.message}")
            return
        }
        coroutineScope {
            for (c in children) {
                val path = joinPath(relDir, sanitizeName(c.name))
                if (c.isDir) {
                    launch { walk(tree, c.docId, path) }
                } else if (seen.add(path)) {
                    files.add(FileItem(LocalFs.docUri(tree, c.docId), c.size, path))
                    scanned.incrementAndGet()
                }
            }
        }
    }

    private suspend fun walkFile(dir: File, relDir: String) {
        if (relDir.isNotEmpty()) dirs.add(relDir)
        val children = dir.listFiles()
        if (children == null) {
            failed.incrementAndGet()
            logs.add("FAILED to read folder $relDir: no access")
            return
        }
        coroutineScope {
            for (c in children) {
                val path = joinPath(relDir, sanitizeName(c.name))
                if (c.isDirectory) {
                    launch { walkFile(c, path) }
                } else if (c.isFile && seen.add(path)) {
                    files.add(FileItem(Uri.fromFile(c), c.length(), path))
                    scanned.incrementAndGet()
                }
            }
        }
    }

    suspend fun run(plan: Plan) = coroutineScope {
        if (skipExisting) {
            stage = "Comparing with OneDrive…"
            loadRemoteSizes(plan)
        }
        stage = "Creating folders…"
        createFolders(plan.target, plan.dirs)

        stage = "Uploading…"
        val tiny = plan.files.filter { it.size < GraphClient.TINY_LIMIT }
        val medium = plan.files.filter { it.size >= GraphClient.TINY_LIMIT && it.size <= GraphClient.SIMPLE_LIMIT }
            .sortedByDescending { it.size }
        val large = plan.files.filter { it.size > GraphClient.SIMPLE_LIMIT }.sortedByDescending { it.size }
        // SharePoint throttles (HTTP 429) much sooner than personal OneDrive, so use fewer parallel
        // uploads for shared/SharePoint folders. Fewer throttles = faster and error-free overall.
        val shared = plan.target.baseItemId != null
        workers(plan.target, tiny, if (shared) 8 else TINY_WORKERS)
        workers(plan.target, medium, if (shared) 4 else MEDIUM_WORKERS)
        workers(plan.target, large, if (shared) 2 else LARGE_WORKERS)
    }

    private suspend fun loadRemoteSizes(plan: Plan) {
        val folders = plan.files.map { it.relRemote.substringBeforeLast('/', "") }.toSet()
        val gate = Semaphore(8)
        coroutineScope {
            for (d in folders) {
                launch {
                    val m = gate.withPermit { graph.listRemote(plan.target, d) }
                    if (m != null) for ((name, size) in m) remoteSizes[joinPath(d, name)] = size
                }
            }
        }
    }

    private suspend fun createFolders(target: RemoteTarget, all: Set<String>) {
        val levels = all.filter { it.isNotEmpty() }.groupBy { d -> d.count { it == '/' } }.toSortedMap()
        val gate = Semaphore(10)
        for ((_, level) in levels) {
            coroutineScope {
                for (chunk in level.chunked(20)) {
                    launch { gate.withPermit { graph.ensureFolders(target, chunk) } }
                }
            }
        }
    }

    private fun CoroutineScope.workers(target: RemoteTarget, list: List<FileItem>, count: Int) {
        if (list.isEmpty()) return
        val next = AtomicInteger(0)
        repeat(minOf(count, list.size)) {
            launch {
                while (true) {
                    val i = next.getAndIncrement()
                    if (i >= list.size) break
                    uploadOne(target, list[i])
                }
            }
        }
    }

    private fun isRetryable(e: Exception): Boolean {
        if (e !is java.io.IOException) return false
        if (e !is GraphException) return true
        val m = e.message.orEmpty()
        return listOf("HTTP 404", "HTTP 409", "HTTP 423", "HTTP 5", "HTTP 429", "mismatch", "confirm", "finish")
            .any { m.contains(it) }
    }

    private suspend fun uploadOne(target: RemoteTarget, f: FileItem) {
        if (skipExisting && remoteSizes[f.relRemote] == f.size) {
            skipped.incrementAndGet()
            doneBytes.addAndGet(f.size)
            verifiedFiles.incrementAndGet()
            doneFiles.incrementAndGet()
            return
        }
        var attempt = 0
        while (true) {
            var sent = 0L
            try {
                graph.uploadFile(resolver, f.uri, f.size, target, f.relRemote) { n ->
                    sent += n
                    doneBytes.addAndGet(n)
                }
                verifiedFiles.incrementAndGet()
                doneFiles.incrementAndGet()
                return
            } catch (e: CancellationException) {
                doneBytes.addAndGet(-sent)
                throw e
            } catch (e: NotSignedInException) {
                throw e
            } catch (e: Exception) {
                doneBytes.addAndGet(-sent)
                // SharePoint can answer 404/409/423 for a moment right after folders are created
                // or while it indexes a file - one or two quiet retries fixes these.
                if (attempt < 2 && isRetryable(e)) {
                    attempt++
                    delay(1500L * attempt)
                    continue
                }
                failed.incrementAndGet()
                logs.add("FAILED ${f.relRemote}: ${e.message}")
                return
            }
        }
    }
}
