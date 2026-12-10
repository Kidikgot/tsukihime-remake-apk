package app.tsukihime.remaster.allages

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import org.json.JSONObject
import java.io.File

/**
 * Bridges WebView save import/export and automatic localStorage backup to Android native storage.
 *
 * Solved WebView compatibility gaps:
 * 1. Intercepts `textFileUserDownload` (`Blob` + `URL.createObjectURL` + `<a download="...thfull">`)
 *    before `URL.revokeObjectURL` destroys the blob, passing the file bytes to Android's native
 *    SAF document saver (`ACTION_CREATE_DOCUMENT`) so `.thfull` / `.thweb` exports save cleanly.
 * 2. Polyfills `window.launchQueue` (PWA File Handling API) so opening `.thfull` files from
 *    Android's file manager or the quick Back-button menu routes directly into the game's native
 *    `pwa-file-handler.ts` -> `importGameDataFromJSON()` importer!
 * 3. Provides lossless `localStorage` auto-backup to app storage on backgrounding (`onPause`)
 *    so progress is protected even if WebView cache is ever cleared.
 */
class SaveBridge(
    private val context: Context,
    private val onRequestSaveExportFile: (fileName: String, bytes: ByteArray) -> Unit,
    private val onToastMessage: (message: String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    companion object {
        const val JS_BRIDGE_NAME = "TsukiNativeBridge"
        private const val AUTO_BACKUP_DIR = "autobackup"
        private const val AUTO_BACKUP_FILE = "localStorage_autobackup.json"
        private const val EXPORT_COPY_DIR = "exports"

        /**
         * Injected into the page to hook Blob downloads, polyfill PWA `window.launchQueue`,
         * and expose lossless localStorage snapshot/restore helpers.
         */
        val CLIENT_HOOK_SCRIPT = """
            (function() {
                if (window.__TSUKI_APK_BRIDGE_INSTALLED__) return;
                window.__TSUKI_APK_BRIDGE_INSTALLED__ = true;

                // 1. Keep short-lived references to ObjectURL Blobs so synchronous URL.revokeObjectURL
                // right after anchor.click() in textFileUserDownload() never loses the Blob!
                const blobMap = new Map();
                const origCreateObjectURL = URL.createObjectURL.bind(URL);
                URL.createObjectURL = function(obj) {
                    const url = origCreateObjectURL(obj);
                    if (obj instanceof Blob) {
                        blobMap.set(url, obj);
                        setTimeout(function() { blobMap.delete(url); }, 60000);
                    }
                    return url;
                };

                function blobToBase64(blob) {
                    return new Promise(function(resolve, reject) {
                        const reader = new FileReader();
                        reader.onloadend = function() {
                            const res = String(reader.result || '');
                            const comma = res.indexOf(',');
                            resolve(comma >= 0 ? res.substring(comma + 1) : res);
                        };
                        reader.onerror = reject;
                        reader.readAsDataURL(blob);
                    });
                }

                async function handleAnchorDownload(anchor) {
                    if (!anchor) return false;
                    const href = String(anchor.href || anchor.getAttribute('href') || '');
                    const downloadAttr = anchor.getAttribute('download');
                    if (!href.startsWith('blob:') && !href.startsWith('data:')) {
                        return false;
                    }
                    const fileName = (downloadAttr && downloadAttr.trim()) ? downloadAttr.trim() : 'tsukihime_save.thfull';
                    try {
                        let blob = blobMap.get(href);
                        if (!blob) {
                            const resp = await fetch(href);
                            blob = await resp.blob();
                        }
                        const b64 = await blobToBase64(blob);
                        if (window.TsukiNativeBridge && window.TsukiNativeBridge.saveExportedFile) {
                            window.TsukiNativeBridge.saveExportedFile(fileName, b64);
                            return true;
                        }
                    } catch (err) {
                        console.error('[TsukiAPK] Blob export error:', err);
                        if (window.TsukiNativeBridge && window.TsukiNativeBridge.notifyToast) {
                            window.TsukiNativeBridge.notifyToast('导出存档出错: ' + (err && err.message ? err.message : err));
                        }
                    }
                    return false;
                }

                // Hook programmatic a.click() (used by tsukiweb-common textFileUserDownload)
                const origAnchorClick = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function() {
                    const href = String(this.href || this.getAttribute('href') || '');
                    if ((href.startsWith('blob:') || href.startsWith('data:')) && this.hasAttribute('download')) {
                        handleAnchorDownload(this);
                        return;
                    }
                    return origAnchorClick.apply(this, arguments);
                };

                // Also intercept user-initiated clicks on <a download href="blob:...">
                document.addEventListener('click', function(e) {
                    const target = e.target && e.target.closest ? e.target.closest('a[download]') : null;
                    if (target) {
                        const href = String(target.href || target.getAttribute('href') || '');
                        if (href.startsWith('blob:') || href.startsWith('data:')) {
                            e.preventDefault();
                            e.stopPropagation();
                            handleAnchorDownload(target);
                        }
                    }
                }, true);

                // 2. Polyfill PWA window.launchQueue so external .thfull files route straight
                // into the game's built-in pwa-file-handler.ts -> importGameDataFromJSON()
                if (!('launchQueue' in window)) {
                    const pendingParams = [];
                    let currentConsumer = null;
                    window.launchQueue = {
                        setConsumer: function(consumer) {
                            if (typeof consumer === 'function') {
                                currentConsumer = consumer;
                                while (pendingParams.length > 0) {
                                    const params = pendingParams.shift();
                                    try { currentConsumer(params); } catch (e) { console.error(e); }
                                }
                            }
                        },
                        __enqueueExternalFile: function(fileName, textContent) {
                            const file = new File([textContent], fileName, { type: 'application/json' });
                            const handle = {
                                kind: 'file',
                                name: fileName,
                                getFile: function() { return Promise.resolve(file); }
                            };
                            const launchParams = { files: [handle] };
                            if (currentConsumer) {
                                currentConsumer(launchParams);
                                return true;
                            } else {
                                pendingParams.push(launchParams);
                                return false;
                            }
                        }
                    };
                }

                // 3. Helper for importing external save files (.thfull, .thweb, or full localStorage snapshot)
                window.__tsukiHandleExternalSaveBase64 = function(fileName, b64Content) {
                    try {
                        const binary = atob(b64Content);
                        const bytes = new Uint8Array(binary.length);
                        for (let i = 0; i < binary.length; i++) {
                            bytes[i] = binary.charCodeAt(i);
                        }
                        const text = new TextDecoder('utf-8').decode(bytes);
                        const parsed = JSON.parse(text);

                        // Case A: Native full localStorage mirror snapshot created by APK emergency backup
                        if (parsed && parsed.__tsuki_apk_ls_snapshot__ === true && parsed.entries && typeof parsed.entries === 'object') {
                            Object.keys(parsed.entries).forEach(function(k) {
                                localStorage.setItem(k, String(parsed.entries[k]));
                            });
                            if (window.TsukiNativeBridge) {
                                window.TsukiNativeBridge.notifyToast('全量快照存档恢复成功，正在刷新画面…');
                            }
                            setTimeout(function() { window.location.reload(); }, 400);
                            return;
                        }

                        // Case B: Official .thfull file -> dispatch to game's own PWA launchQueue consumer if available
                        if (window.launchQueue && typeof window.launchQueue.__enqueueExternalFile === 'function' &&
                            (fileName.toLowerCase().endsWith('.thfull') || (parsed && typeof parsed === 'object' && ('saveStates' in parsed || 'settings' in parsed)))) {
                            const safeFullName = fileName.toLowerCase().endsWith('.thfull') ? fileName : (fileName + '.thfull');
                            const handledImmediately = window.launchQueue.__enqueueExternalFile(safeFullName, text);
                            if (handledImmediately) {
                                if (window.TsukiNativeBridge) {
                                    window.TsukiNativeBridge.notifyToast('已触发存档导入：' + fileName);
                                }
                                return;
                            }
                        }

                        if (window.TsukiNativeBridge) {
                            window.TsukiNativeBridge.notifyToast('请在游戏「设置 → 高级 → 导入数据」或「存档」页点导入以加载 ' + fileName);
                        }
                    } catch (e) {
                        console.error('[TsukiAPK] External save parse error:', e);
                        if (window.TsukiNativeBridge) {
                            window.TsukiNativeBridge.notifyToast('存档文件解析失败，请确认选择的是有效的 .thfull 或 .thweb 文件');
                        }
                    }
                };

                // 4. Lossless localStorage dump for automatic background backup & one-click snapshot export
                window.__tsukiCollectLocalStorageSnapshot = function(triggerExportFileName) {
                    try {
                        if (!window.localStorage || localStorage.length === 0) {
                            if (triggerExportFileName && window.TsukiNativeBridge) {
                                window.TsukiNativeBridge.notifyToast('当前暂无存档数据可导出');
                            }
                            return;
                        }
                        const entries = {};
                        for (let i = 0; i < localStorage.length; i++) {
                            const k = localStorage.key(i);
                            if (k !== null) {
                                entries[k] = localStorage.getItem(k);
                            }
                        }
                        const payload = JSON.stringify({
                            __tsuki_apk_ls_snapshot__: true,
                            exportedAt: new Date().toISOString(),
                            entries: entries
                        });
                        if (triggerExportFileName) {
                            const blob = new Blob([payload], { type: 'application/json' });
                            blobToBase64(blob).then(function(b64) {
                                window.TsukiNativeBridge.saveExportedFile(triggerExportFileName, b64);
                            });
                        } else if (window.TsukiNativeBridge && window.TsukiNativeBridge.autoBackupLocalStorage) {
                            window.TsukiNativeBridge.autoBackupLocalStorage(payload);
                        }
                    } catch (e) {
                        console.error('[TsukiAPK] Snapshot error:', e);
                    }
                };
            })();
        """.trimIndent()
    }

    @JavascriptInterface
    fun saveExportedFile(fileName: String, base64Data: String) {
        try {
            val bytes = Base64.decode(base64Data, Base64.DEFAULT)
            val safeName = fileName.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank {
                "tsukihime_backup.thfull"
            }

            // Always save an automatic local copy inside app external files first so it's never lost
            saveLocalExportCopy(safeName, bytes)

            mainHandler.post {
                onRequestSaveExportFile(safeName, bytes)
            }
        } catch (e: Exception) {
            mainHandler.post {
                onToastMessage("导出存档失败: ${e.localizedMessage ?: "解码错误"}")
            }
        }
    }

    @JavascriptInterface
    fun autoBackupLocalStorage(snapshotJson: String) {
        if (snapshotJson.isBlank()) return
        try {
            writeAtomicBackup(File(context.filesDir, AUTO_BACKUP_DIR), snapshotJson)
            context.getExternalFilesDir(AUTO_BACKUP_DIR)?.let { extDir ->
                writeAtomicBackup(extDir, snapshotJson)
            }
        } catch (_: Exception) {
            // Silent background backup
        }
    }

    @JavascriptInterface
    fun notifyToast(message: String) {
        if (message.isBlank()) return
        mainHandler.post {
            onToastMessage(message)
        }
    }

    fun readLatestAutoBackup(): String? {
        val candidates = listOfNotNull(
            context.getExternalFilesDir(AUTO_BACKUP_DIR)?.let { File(it, AUTO_BACKUP_FILE) },
            File(File(context.filesDir, AUTO_BACKUP_DIR), AUTO_BACKUP_FILE)
        )
        val newest = candidates.filter { it.exists() && it.length() > 10 }
            .maxByOrNull { it.lastModified() } ?: return null

        return try {
            val text = newest.readText(Charsets.UTF_8)
            val json = JSONObject(text)
            if (json.optBoolean("__tsuki_apk_ls_snapshot__", false) &&
                (json.optJSONObject("entries")?.length() ?: 0) > 0
            ) {
                text
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun saveLocalExportCopy(fileName: String, bytes: ByteArray) {
        try {
            val dir = context.getExternalFilesDir(EXPORT_COPY_DIR)
                ?: File(context.filesDir, EXPORT_COPY_DIR)
            if (!dir.exists()) dir.mkdirs()
            File(dir, fileName).writeBytes(bytes)
        } catch (_: Exception) {
        }
    }

    private fun writeAtomicBackup(dir: File, content: String) {
        if (!dir.exists()) dir.mkdirs()
        val tmpFile = File(dir, "$AUTO_BACKUP_FILE.tmp")
        val targetFile = File(dir, AUTO_BACKUP_FILE)
        tmpFile.writeText(content, Charsets.UTF_8)
        if (targetFile.exists()) {
            targetFile.delete()
        }
        tmpFile.renameTo(targetFile)
    }
}
