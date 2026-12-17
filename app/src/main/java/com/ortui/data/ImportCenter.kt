// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import android.net.Uri
import com.ortui.model.DeviceProfile
import com.ortui.model.SystemImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 导入任务的应用级宿主。
 *
 * 导入原来挂在页面的 rememberCoroutineScope 上，切一个 Tab 整包解到一半就没了。
 * 这里把任务放在进程级作用域里跑，页面只订阅状态：切页面、锁屏、回来接着看进度，
 * 解包本身不受影响。分区勾选也保存在这里，退出向导再进来不会丢。
 */
object ImportCenter {

    enum class Stage { IDLE, PREPARING, READY, RUNNING, DONE, FAILED }

    data class State(
        val stage: Stage = Stage.IDLE,
        val pct: Int = 0,
        val message: String = "",
        val prepared: RomImporter.Prepared? = null,
        val choices: List<ImportPartitions.Choice> = emptyList(),
        val image: SystemImage? = null,
        val error: String? = null,
        val startedAt: Long = 0L,
        val finishedAt: Long = 0L,
        /** 最近一次进度真的往前走的时间，用来说「已 Ns 无进位」而不是假装在跑。 */
        val lastBeatAt: Long = 0L
    ) {
        val busy: Boolean get() = stage == Stage.PREPARING || stage == Stage.RUNNING
        val running: Boolean get() = stage == Stage.RUNNING
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private var job: Job? = null

    fun prepare(context: Context, repo: RomRepository, uri: Uri, profiles: List<DeviceProfile>) {
        if (_state.value.busy) return
        job?.cancel()
        job = scope.launch {
            _state.value = State(stage = Stage.PREPARING, pct = 0, message = "读取安装包")
            try {
                val prepared = RomImporter(context.applicationContext, repo).prepare(uri, profiles) { pct, msg ->
                    _state.value = _state.value.copy(pct = pct, message = msg)
                }
                _state.value = State(
                    stage = Stage.READY,
                    pct = 0,
                    message = "体检完成 · 选择要解出的分区",
                    prepared = prepared,
                    choices = if (prepared.pkg.payloadParts.isNotEmpty()) {
                        ImportPartitions.fromPayload(prepared.pkg.payloadParts)
                    } else {
                        ImportPartitions.fromEntries(prepared.pkg.entries.map { it.name to it.size })
                    }
                )
            } catch (e: CancellationException) {
                _state.value = State(stage = Stage.IDLE)
                throw e
            } catch (e: Exception) {
                _state.value = State(
                    stage = Stage.FAILED,
                    message = "无法读取安装包",
                    error = e.message ?: e.javaClass.simpleName,
                    finishedAt = System.currentTimeMillis()
                )
            }
        }
    }

    fun start(context: Context, repo: RomRepository) {
        val s = _state.value
        val prepared = s.prepared ?: return
        if (s.stage != Stage.READY) return
        val only = ImportPartitions.selectedKeys(s.choices).ifEmpty { null }
        job?.cancel()
        job = scope.launch {
            _state.value = s.copy(
                stage = Stage.RUNNING,
                pct = 14,
                message = "开始解包",
                startedAt = System.currentTimeMillis(),
                lastBeatAt = System.currentTimeMillis()
            )
            // Last line of defence. Every unpacker has its own stall guard, but a page that
            // sat on "61% / 等待中" for minutes proved one of them can fail silently. If the
            // percentage and the message both stop changing for two minutes, the task is
            // stopped and said so — the user retries instead of waiting on a dead number.
            var lastPct = -1
            var lastMsg = ""
            var quietSince = System.currentTimeMillis()
            val watchdog = launch {
                while (true) {
                    kotlinx.coroutines.delay(3_000)
                    val now = _state.value
                    if (now.stage != Stage.RUNNING) return@launch
                    if (now.pct != lastPct || now.message != lastMsg) {
                        lastPct = now.pct
                        lastMsg = now.message
                        quietSince = System.currentTimeMillis()
                        _state.value = now.copy(lastBeatAt = quietSince)
                    } else if (System.currentTimeMillis() - quietSince > 120_000) {
                        _state.value = now.copy(
                            stage = Stage.FAILED,
                            message = "解包停滞 120 秒，已停止",
                            error = "${now.pct}% · ${now.message} —— 卡在这个分区不再前进。" +
                                "重试会跳过卡住的分区继续；也可以只勾 system/vendor/boot 再导一次。",
                            finishedAt = System.currentTimeMillis()
                        )
                        job?.cancel()
                        return@launch
                    }
                }
            }
            try {
                val image = RomImporter(context.applicationContext, repo).run(prepared, only) { pct, msg ->
                    _state.value = _state.value.copy(pct = pct, message = msg)
                }
                watchdog.cancel()
                _state.value = _state.value.copy(
                    stage = Stage.DONE,
                    pct = 100,
                    message = "导入完成 · ${image.name}",
                    image = image,
                    finishedAt = System.currentTimeMillis()
                )
            } catch (e: CancellationException) {
                watchdog.cancel()
                if (_state.value.stage == Stage.FAILED) throw e
                _state.value = _state.value.copy(stage = Stage.IDLE, pct = 0, message = "已取消")
                throw e
            } catch (e: Exception) {
                watchdog.cancel()
                if (_state.value.stage == Stage.FAILED) throw e
                _state.value = _state.value.copy(
                    stage = Stage.FAILED,
                    message = "导入失败",
                    error = e.message ?: e.javaClass.simpleName,
                    finishedAt = System.currentTimeMillis()
                )
            }
        }
    }

    fun toggle(key: String) {
        val s = _state.value
        if (s.stage != Stage.READY) return
        _state.value = s.copy(choices = ImportPartitions.toggle(s.choices, key))
    }

    fun selectAll(selected: Boolean) {
        val s = _state.value
        if (s.stage != Stage.READY) return
        _state.value = s.copy(choices = ImportPartitions.selectAll(s.choices, selected))
    }

    /** 取消：解包协程被取消，RomImporter 自己删半成品目录。 */
    fun cancel() {
        job?.cancel()
        job = null
        val s = _state.value
        _state.value = if (s.stage == Stage.RUNNING || s.stage == Stage.PREPARING) {
            State(stage = Stage.IDLE, message = "已取消")
        } else s
    }

    fun reset() {
        if (_state.value.busy) return
        job?.cancel()
        job = null
        _state.value = State()
    }
}