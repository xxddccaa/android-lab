# Kotlin 协程与结构化并发：从 Go 的 goroutine / errgroup 说起（Lab 01）

> 配套实验模块：`labs/01-coroutines-structured-concurrency`。全部 9 个单测运行在 `runTest` 虚拟时间上，纯 JVM 秒级完成，零 `Thread.sleep`、零残留任务。

## 1. 一句话直觉 + 跨栈类比

**一句话直觉：** 结构化并发让协程的生命周期像调用栈一样嵌套：**父作用域活着，子协程才有合法身份；父取消，子协程级联取消；子协程失败是“全军覆没”还是“局部隔离”，由父作用域的 `Job` / `SupervisorJob` 决定。**

如果你写过 Go，会发现 Kotlin 协程要解决的问题和 `goroutine` + `context.Context` + `errgroup` 是同一类：

| Go | Kotlin Coroutines | 对应语义 |
| --- | --- | --- |
| `goroutine` | `launch` / `async` + `suspend` 函数 | 并发执行单元 |
| `context.WithCancel` + `ctx.Done()` | `Job` + 取消传播 | 取消信号与父子生命周期 |
| `errgroup.WithContext(ctx)` | `coroutineScope` + `async` / `launch` | 一个子任务失败，兄弟任务全部取消，并向上返回错误 |
| 每个子任务单独处理错误、不共享 cancel | `supervisorScope` / `SupervisorJob` | 等待所有子任务结束，但局部失败不拖垮兄弟 |
| `defer` / 退出前 cleanup | `try` / `finally` + `withContext(NonCancellable)` | 取消后的资源清理 |

几个容易说错的细节先对齐：

- Go 的 `errgroup.WithContext(ctx)` 在第一个非 nil 错误出现时会取消派生出的 `ctx`，但**不会强行杀死 goroutine**；其他 goroutine 必须自己监听 `ctx.Done()` 并返回，`Wait()` 会等它们全部结束。
- Kotlin 的 `coroutineScope` 同样是协作式取消：一个子协程抛非取消异常时，父 `Job` 会取消所有兄弟并等待它们结束，再把原始异常抛给调用方。区别在于：Kotlin 把父子 `Job` 关系内置在 `CoroutineScope` 中，不需要像 Go 那样手动把 `ctx` 穿到每一层函数签名里。
- `Job.cancel()` 和 Go 的 `context.CancelFunc` 一样只是“发出取消请求”：`delay`、挂起点、`ensureActive()` 等协作点才会响应；CPU 死循环里不检查取消，协程一样停不下来。

如果你更熟悉 React 或 Linux：

- React 的 `useEffect` cleanup + `AbortController`，本质上是在组件卸载时主动取消副作用。Android 里对应的不是“一个 scope 管所有页面”，而是按生命周期边界选作用域：`Activity` 整体生命周期用 `lifecycleScope`；`Fragment` 的视图工作（更新 View、动画、收集驱动 UI 的流）用 `viewLifecycleOwner.lifecycleScope`，它在 `onDestroyView` 时取消，避免持有已经销毁的视图；需要跨屏幕旋转继续存在的数据/业务逻辑放在 `viewModelScope`，它在 ViewModel 被清除（`onCleared`）时才取消，旋转屏幕不会清掉它。这样“离开页面/销毁视图 → 取消对应子协程”由 `CoroutineScope` 的 `Job` 树自动级联，而不是在每个 effect 里手写 cleanup。
- Linux 的 cgroup / 进程组提供父子层级的资源归属直觉，但内核 `SIGKILL` 是强杀；协程取消是用户态协作式的，必须靠代码在挂起点或检查点配合。

**为什么 Android 上必须结构化并发？** 页面和视图有明确的生命周期。用户返回退出页面、Fragment 视图销毁、Activity 销毁重建时，如果还用 `GlobalScope` 或不受生命周期管理的回调跑网络请求，会出现三类典型事故：

1. **内存泄漏**：请求还活着，持有已销毁的 Activity / View 引用，GC 回收不掉。
2. **无效回调 / 崩溃**：请求返回后去更新已经销毁的 UI 或已清空的 Adapter，轻则脏数据，重则崩溃。
3. **重复请求与状态错乱**：旧请求没取消，新页面又发起一份，晚到的旧结果覆盖新状态。

再强调两个容易混淆的边界：第一，屏幕旋转不等于 ViewModel 被清理，`viewModelScope` 可以跨旋转继续工作；真正需要在视图销毁时停掉的 Fragment 视图任务应绑定 `viewLifecycleOwner.lifecycleScope`。第二，**进程被杀**（系统回收或崩溃终止）会直接结束整个进程，进程内不会留下旧协程继续回调，也不保证 `finally` 清理一定执行；它不属于“进程内协程泄漏”，不能和页面/视图销毁混为一谈。

`viewModelScope` / `lifecycleScope` / `viewLifecycleOwner.lifecycleScope` 都是绑定了相应生命周期的 `CoroutineScope`（`viewModelScope` 内部还用了 `SupervisorJob`，避免一个子任务失败把整个 ViewModel 作用域干掉）。接下来 3 组实验，正好对应取消传播、故障隔离与协作取消这些现实问题。

## 2. 3 组踩坑版 vs 正解版真实实验 + 实跑单测输出

源码分工很薄：`CoroutineExperiments.kt` 放 3 组 Bad / Good 对照，`CoroutineExperimentsTest.kt` 用 JUnit 5 + `kotlinx-coroutines-test` 的 `runTest` 虚拟时间逐条断言行为差异。

```bash
./gradlew --no-daemon --console=plain :labs:01-coroutines-structured-concurrency:test
```

先看源码顶部的虚拟时间常量（`CoroutineExperiments.kt`）：

```kotlin
const val TICK_INTERVAL_MS = 100L
private const val CANCEL_AFTER_MS = 150L
private const val CLEANUP_DELAY_MS = 20L
```

### 实验 1：`GlobalScope` 泄漏 vs `coroutineScope` 结构化取消

场景：页面作用域在 150ms 时被取消，但一个每 100ms 打一次心跳的 ticker 被错误地启动在了 `GlobalScope`。

**踩坑版（Bad）：**

```kotlin
// GlobalScope has no parent Job, so cancelling the screen cannot reach this ticker; callers must cancel the returned Job.
@OptIn(DelicateCoroutinesApi::class)
fun launchLeakyTicker(
    dispatcher: CoroutineDispatcher,
    onTick: (Int) -> Unit,
): Job = GlobalScope.launch(dispatcher) {
    var tick = 0
    while (true) {
        delay(TICK_INTERVAL_MS)
        tick += 1
        onTick(tick)
    }
}
```

**正解版（Good）：**

```kotlin
// coroutineScope binds this child to the caller's Job, so parent cancellation propagates automatically.
suspend fun runStructuredTicker(onTick: (Int) -> Unit) {
    coroutineScope {
        launch {
            var tick = 0
            while (true) {
                delay(TICK_INTERVAL_MS)
                tick += 1
                onTick(tick)
            }
        }
    }
}
```

单测怎么实证：

- Bad 用例创建 `parentScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))`，让页面协程持有 `launchLeakyTicker` 返回的 `Job`。虚拟时间走到 150ms 时 `ticks == [1]`；随后 `parentScope.cancel()`，再推进 200ms，`ticks` 继续变成 `[1, 2, 3]`，且 `leakedJob.isActive == true`。测试在 `finally` 里显式 `cancelAndJoin()` 回收，回收后再推进时间 `ticks` 不再增长，确保不留僵尸任务。
- Good 用例在 150ms 时执行同样的 `parentScope.cancel()`，`pageJob.isCancelled == true`，再推进 200ms，`ticks` 仍然停留在 `[1]`。

差异的根因：`GlobalScope` 没有父 `Job`，它是一个根协程，`parentScope.cancel()` 的取消信号根本传不到它；而且父作用域也不会等待它结束。`coroutineScope` 会在当前协程下创建一个子 `Job`，把调用方的 `Job` 作为父节点：父取消，子自动取消；`coroutineScope` 还会等所有子协程真正结束后才返回或抛异常。这也是为什么 Bad 函数必须把 `Job` 返回给测试做显式清理——现实里漏掉这一步，就是页面退出后还在后台跑、还持有 UI 引用的泄漏源头。

### 实验 2：`coroutineScope` 全军覆没 vs `supervisorScope` + `SupervisorJob` 故障隔离

场景：首页并发拉取 `feed`、`weather`、`recommendations` 三张卡片接口，`weather` 在 50ms 时抛异常，另外两张需要 100ms 才成功。

**踩坑版（Bad）：**

```kotlin
// coroutineScope fails fast: one failing child cancels every sibling and rethrows the original failure.
suspend fun loadDashboardFailFast(
    loadFeed: suspend () -> String,
    loadWeather: suspend () -> String,
    loadRecommendations: suspend () -> String,
): Map<String, String> = coroutineScope {
    val feed = async { loadFeed() }
    val weather = async { loadWeather() }
    val recommendations = async { loadRecommendations() }

    mapOf(
        "feed" to feed.await(),
        "weather" to weather.await(),
        "recommendations" to recommendations.await(),
    )
}
```

**正解版（Good）——结果模型与按卡片收集失败：**

```kotlin
data class DashboardSnapshot(
    val cards: Map<String, String>,
    val errors: Map<String, String>,
)

private suspend fun recordCard(
    name: String,
    deferred: Deferred<String>,
    cards: MutableMap<String, String>,
    errors: MutableMap<String, String>,
) {
    try {
        cards[name] = deferred.await()
    } catch (e: CancellationException) {
        // await() throws CancellationException for both caller cancellation and a card-local timeout; propagate only the former.
        currentCoroutineContext().ensureActive()
        errors[name] = e.message ?: e::class.simpleName.orEmpty()
    } catch (e: Exception) {
        errors[name] = e.message ?: e::class.simpleName.orEmpty()
    }
}
```

**正解版（Good）——`supervisorScope` 隔离故障：**

```kotlin
// supervisorScope installs a SupervisorJob so one failing card cannot cancel its healthy siblings.
suspend fun loadDashboardIsolated(
    loadFeed: suspend () -> String,
    loadWeather: suspend () -> String,
    loadRecommendations: suspend () -> String,
): DashboardSnapshot = supervisorScope {
    val feed = async { loadFeed() }
    val weather = async { loadWeather() }
    val recommendations = async { loadRecommendations() }

    val cards = mutableMapOf<String, String>()
    val errors = mutableMapOf<String, String>()

    recordCard("feed", feed, cards, errors)
    recordCard("weather", weather, cards, errors)
    recordCard("recommendations", recommendations, cards, errors)

    DashboardSnapshot(cards.toMap(), errors.toMap())
}
```

单测怎么实证：

- Bad 用例给 `feed` / `recommendations` 挂了 `trackingLoader`；`weather` 50ms 失败后，`loadDashboardFailFast` 抛出 `IllegalStateException("weather unavailable")`，事件列表里 `feed:cancelled`、`recommendations:cancelled` 都出现，且没有任何 `:success`。注意：即使在 `coroutineScope` 里用的是 `async`，子协程失败也会立刻取消父作用域和兄弟，不需要等到 `await()` 才生效；`await()` 只是把异常重新抛给调用方。
- Good 用例断言 `snapshot.cards == mapOf("feed" to "feed", "recommendations" to "recommendations")`，同时 `snapshot.errors == mapOf("weather" to "weather unavailable")`。这里 `weather` 的 `async` 是真的抛出了异常，全靠 `supervisorScope` 拦住失败向上传播才没有取消 `feed` / `recommendations`；`recordCard` 再在 `await()` 时把局部失败收进 `errors`。如果换成 `coroutineScope`，这段代码会直接失败并抛出异常（第 5 节挑战 B 可以亲手验证）。
- `recordCard` 还要区分 `await()` 抛出的 `CancellationException` 到底来自哪里：如果调用方已取消，必须继续向上传播；如果是某张卡片自己的取消或超时（例如卡片内部 `withTimeout` 抛出 `TimeoutCancellationException`）而调用方仍 active，则只应记为这张卡的局部失败。代码用 `currentCoroutineContext().ensureActive()` 做这个判定：调用方已取消时它会立刻抛出取消异常，调用方仍 active 时它正常返回，随后把错误写进 `errors`。两条回归分别锁定这两种情况：① 仅 `feed` 在 25ms 超时（`withTimeout`）时，调用方保持 active，`weather` 与 `recommendations` 仍正常完成，`errors` 中只有 `feed`；② 调用方在 50ms 主动取消时，三张卡全部被取消，`loadDashboardIsolated` 随调用方一起取消，不会返回“局部失败”快照。
- 额外还有一条 `SupervisorJob` 用例：给长期存活的 `CoroutineScope(SupervisorJob() + dispatcher + CoroutineExceptionHandler)` 同时启动两个 `launch`，一个 50ms 失败、一个 100ms 完成；断言 handler 收到 `"weather unavailable"`、兄弟正常完成、父作用域 `isActive` 仍为 `true`。这展示了 `viewModelScope` 这类长期作用域的正确处理方式：`SupervisorJob` 只隔离失败，不会自动替你处理异常，`launch` 的异常要交给 `CoroutineExceptionHandler`（或子协程内部自行捕获），测试里不能让异常变成未捕获异常污染其他用例。

一句话选型：整页数据要么全有要么报错的“事务式加载”用 `coroutineScope`；多张独立卡片允许局部降级的场景用 `supervisorScope` / `SupervisorJob`。

### 实验 3：`catch (e: Exception)` 吞掉 `CancellationException` vs 显式重抛 + `NonCancellable` 清理

场景：worker 每 100ms 做一次工作，`CANCEL_AFTER_MS = 150L` 时调用方取消它——此时第一次 `work-1` 已经完成，第二次 `delay` 正在挂起。

**踩坑版（Bad）：**

```kotlin
suspend fun runCancellationSwallowingWorker(events: MutableList<String>) {
    coroutineScope {
        val worker = launch {
            repeat(3) { index ->
                try {
                    delay(TICK_INTERVAL_MS)
                    events += "work-${index + 1}"
                } catch (e: Exception) {
                    // Catching Exception also catches CancellationException, so the loop ignores cancellation and keeps running.
                    events += if (e is CancellationException) {
                        "swallowed:CancellationException"
                    } else {
                        "swallowed:${e::class.simpleName}"
                    }
                }
            }
            events += "zombie-finished"
        }
        delay(CANCEL_AFTER_MS)
        worker.cancelAndJoin()
    }
}
```

**正解版（Good）：**

```kotlin
suspend fun runCancellationAwareWorker(events: MutableList<String>) {
    coroutineScope {
        val worker = launch {
            try {
                repeat(3) { index ->
                    delay(TICK_INTERVAL_MS)
                    events += "work-${index + 1}"
                }
            } catch (e: CancellationException) {
                events += "cancellation-rethrown"
                throw e
            } finally {
                withContext(NonCancellable) {
                    // Suspending cleanup must opt out of cancellation or it is skipped as soon as the job is cancelled.
                    delay(CLEANUP_DELAY_MS)
                    events += "cleanup-finished"
                }
            }
        }
        delay(CANCEL_AFTER_MS)
        worker.cancelAndJoin()
    }
}
```

单测怎么实证：

- Bad 用例的最终 `events` 是 `[work-1, swallowed:CancellationException, swallowed:CancellationException, zombie-finished]`。在 JVM 上，取消协程抛出的实际类型是 `JobCancellationException`，它继承自 `kotlinx.coroutines.CancellationException`（后者又继承 `IllegalStateException` → `RuntimeException` → `Exception`），所以 `catch (e: Exception)` 天然会把它一起吞掉。代码里用 `e is CancellationException` 把标签统一成 `swallowed:CancellationException`，方便断言。
- Good 用例的最终 `events` 是 `[work-1, cancellation-rethrown, cleanup-finished]`：取消异常被重抛，循环立刻停止；`finally` 里的挂起清理在 `withContext(NonCancellable)` 中真正等完 20ms 虚拟时间并记录完成。

这里有一个必须说清的细节：Bad 里吞掉 `CancellationException` **并不会让已经被取消的 `Job` 复活**。协程的 `Job` 仍处于 cancelled 状态，所以下一轮循环里的 `delay` 会立刻再次抛 `CancellationException`。真正的危险是：代码在每个 `catch` 里继续执行了取消后的逻辑（例子里的循环和 `zombie-finished`），现实里可能是继续写数据库、重复关闭连接、发送过期回调，甚至在一个不挂起的 `while` 循环里永远跑下去。取消是协作式的，只有把 `CancellationException` 重抛，父作用域才能尽快完成取消；而 `finally` 中若还需要执行挂起式清理，就必须用 `withContext(NonCancellable)`，否则取消状态下的 `delay` / I/O 会立刻抛异常，清理直接被跳过。注意 `NonCancellable` 要克制使用，只包真正必要的短清理，并配合超时，避免长时间拖住取消。

### 实跑单测输出

`./gradlew --no-daemon --console=plain :labs/01-coroutines-structured-concurrency:test` 的真实通过输出（9/9，已去除本机绝对路径；耗时随机器波动）：

```text
> Task :labs:01-coroutines-structured-concurrency:test

CoroutineExperimentsTest > fault isolation - coroutineScope cancels sibling cards when one card fails() PASSED

CoroutineExperimentsTest > leak - GlobalScope ticker keeps running after parent scope is cancelled() PASSED

CoroutineExperimentsTest > cancellation - catch Exception swallows CancellationException and keeps running() PASSED

CoroutineExperimentsTest > fault isolation - supervisorScope keeps healthy cards when one card fails() PASSED

CoroutineExperimentsTest > fault isolation - single card timeout is recorded while caller stays active() PASSED

CoroutineExperimentsTest > leak - coroutineScope ticker stops when parent scope is cancelled() PASSED

CoroutineExperimentsTest > fault isolation - SupervisorJob keeps siblings alive and routes failures to handler() PASSED

CoroutineExperimentsTest > fault isolation - caller cancellation propagates through loadDashboardIsolated() PASSED

CoroutineExperimentsTest > cancellation - rethrowing and NonCancellable cleanup stops work and finishes cleanup() PASSED

BUILD SUCCESSFUL in 5s
4 actionable tasks: 4 executed
```

模块清理后带 `--info` 重跑（`:test` 若已 `UP-TO-DATE` 不会重新生成所展示的报告日志，因此显式清理模块或加 `--rerun-tasks`）：

```bash
./gradlew --no-daemon --console=plain :labs/01-coroutines-structured-concurrency:clean :labs/01-coroutines-structured-concurrency:test --info
```

关键构建实证如下（路径前缀已脱敏）：

```text
> Task :labs:01-coroutines-structured-concurrency:clean
...
> Task :labs:01-coroutines-structured-concurrency:test
Finished generating test XML results (0.006 secs) into: labs/01-coroutines-structured-concurrency/build/test-results/test
Finished generating test html results (0.006 secs) into: labs/01-coroutines-structured-concurrency/build/reports/tests/test
BUILD SUCCESSFUL in 5s
5 actionable tasks: 5 executed
```

JUnit 报告显示 `tests="9" skipped="0" failures="0" errors="0"`，测试总耗时约 0.06s——全部用 `runTest` 虚拟时间推进，没有 `Thread.sleep`，也没有残留协程。

## 3. 一张 Mermaid 底层原理图

把两条传播路径分开看：**取消信号只管向下传播；异常默认向上传播，再由父作用域决定是否向下级联取消。**

```mermaid
flowchart TB
    OUTER["外层/父作用域取消"]
    OWNER["独立作用域所有者显式 cancel() / ViewModel clear()"]

    subgraph NORMAL[coroutineScope 与 Job]
        S1["CoroutineScope"] --> J1["Job（父）"]
        J1 --> A1["Child A"]
        J1 --> B1["Child B"]
        J1 --> C1["Child C（失败）"]
        C1 -->|1. 非取消异常上抛| J1
        J1 -->|2. 取消信号向下级联| A1
        J1 -->|2. 取消信号向下级联| B1
        J1 -->|3. 等全部子协程结束后返回| R1["作用域 Job 完成；失败则重抛"]
    end

    subgraph SUPERVISED[supervisorScope 与带父节点的 SupervisorJob]
        S2["CoroutineScope"] --> J2["SupervisorJob（父）"]
        J2 --> A2["Child A"]
        J2 --> B2["Child B"]
        J2 --> C2["Child C（失败）"]
        C2 -->|1. 失败不取消父与兄弟| HANDLE2["Deferred.await 或 CoroutineExceptionHandler"]
        J2 -.->|2. 外层取消仍向下级联| A2
        J2 -.->|2. 外层取消仍向下级联| B2
        J2 -.->|2. 外层取消仍向下级联| C2
        J2 -->|3. supervisorScope 等块与子任务结束| R2["返回；作用域 Job 完成"]
    end

    subgraph INDEPENDENT[无父节点的独立 SupervisorJob]
        S3["独立 CoroutineScope"] --> J3["SupervisorJob（根，无父 Job）"]
        J3 --> A3["Child A"]
        J3 --> B3["Child B"]
        J3 --> C3["Child C（失败）"]
        C3 -->|1. 失败不取消父与兄弟| HANDLE3["Deferred.await 或 CoroutineExceptionHandler"]
        J3 -.->|2. 显式取消向下级联| A3
        J3 -.->|2. 显式取消向下级联| B3
        J3 -.->|2. 显式取消向下级联| C3
        J3 -->|3. 未显式 cancel/clear| R3["作用域保持 active"]
    end

    OUTER -.->|取消向下传播| J1
    OUTER -.->|取消向下传播| J2
    OWNER -.->|显式取消根作用域| J3
```

读图要点：

- 普通 `Job` / `coroutineScope`：子协程失败先向上触发父节点取消；父节点再把取消信号向下发给所有兄弟；等所有子协程结束，`coroutineScope` 返回，作用域 Job 完成；若有失败则把原始异常抛给调用方。
- `supervisorScope` 与 `SupervisorJob(parent)`：块内部使用 `SupervisorJob`（其父节点是调用方协程的 `Job`），所以子协程失败不会触发父节点取消，兄弟继续跑；但外层/父作用域取消时，取消信号仍会沿实际父子关系向下传播到该作用域及所有子协程。`supervisorScope` 会等块和所有子协程结束后才返回，返回后这个作用域 Job 就完成了，并不会一直 active。
- 独立 `CoroutineScope(SupervisorJob())`：没有父 `Job`，也没有“块结束即完成”的约束；子任务完成后，只要所有者没有显式调用 `cancel()`（ViewModel 场景是 `clear()` 触发 `onCleared()`），它可以继续 active 并接收后续任务（`viewModelScope` 属于这种长期作用域，直到 ViewModel 被清除）。外层取消不会自动波及它，只能由所有者显式取消。
- `SupervisorJob` 只阻断“失败向上传播”，不阻断“取消向下传播”，但**自动向下传播的前提是存在实际父子 Job 关系**：外层/父作用域取消时，普通 `Job`、`supervisorScope` 内的 `SupervisorJob` 和 `SupervisorJob(parent)` 都会把取消信号向下传到所有子协程；无父节点的独立 `SupervisorJob()` 不受外层取消影响，必须显式取消根作用域。
- `supervisorScope` 只隔离子协程内部的失败；如果块自身的代码抛出异常（例如未捕获的 `await()` 失败），该异常会取消其余子任务并从 `supervisorScope` 重抛。

## 4. 3 个直击盲区的灵魂反问 Q&A

### Q1：`runCatching` 会不会吞掉 `CancellationException`？

**会，而且非常隐蔽。** Kotlin 标准库的 `runCatching` 本质是：

```kotlin
try {
    Result.success(block())
} catch (e: Throwable) {
    Result.failure(e)
}
```

它捕获的是 `Throwable`，而 `CancellationException` 也是 `Throwable` 的子类。因为 `runCatching` 是 `inline` 函数，你在 `suspend` 函数里写 `runCatching { api.fetch() }` 或 `runCatching { delay(100) }` 完全可以编译通过，但取消时 `CancellationException` 会被它吃掉并包装成 `Result.failure`，调用方如果不检查，就会把“取消”当成普通业务失败继续往下走——这就回到了实验 3 的僵尸协程问题。

正确做法有两种：

1. 像本单 `recordCard` 一样写出显式 `try/catch`：先捕获 `CancellationException`，再用 `currentCoroutineContext().ensureActive()` 判断调用方是否真的被取消——调用方已取消就让它继续抛出取消异常；调用方仍 active 时，说明这是子任务自身的取消或超时（例如 `TimeoutCancellationException`），可以转成局部业务失败。随后再捕获普通 `Exception` 转成业务结果。
2. 只在不包含挂起调用的纯同步代码里用 `runCatching`；在协程里要么不用它，要么封装一个先重抛 `CancellationException` 的 `runCatchingCancellable`。

另外，`runCatching` 连 `OutOfMemoryError` 这类 `Error` 也会一并捕获，本身就不适合作为协程业务层的万能错误兜底。

### Q2：`launch` 和 `async` 的异常传播有什么区别？在 `supervisorScope` 下又有什么不同？

先把“异常存哪儿”和“会不会取消父作用域”分开：

- **普通 `coroutineScope` / `Job` 层级：**
  - `launch` 返回 `Job`，没有结果值。在普通 `Job` 层级中，子协程出现未处理的非取消异常时会向上取消父 `Job`，进而取消所有兄弟。只有**根 `launch`** 或**受监督的 `launch`**（例如直接挂在 `SupervisorJob` / `supervisorScope` 下的 `launch`）的未处理非取消异常才会交给 `CoroutineExceptionHandler`，没有 handler 就进入线程的未捕获异常处理器。
  - **根 `async` 不会把异常交给 `CoroutineExceptionHandler`**：即使它内部的结构化子 `launch` 失败，异常也会被存进这个 `async` 自己的 `Deferred`，直到调用 `await()` 才抛出。`async` 返回 `Deferred<T>`；在普通结构化作用域里，子 `async` 失败同样会立刻取消父作用域和兄弟，并不需要等 `await()` 才发生——实验 2 的 `loadDashboardFailFast` 已用测试证明：`weather` 在 50ms 失败时，正在等待的 `feed.await()` 和 `recommendations` 都被连带取消，最终调用方收到原始 `IllegalStateException`。
- **`supervisorScope` / `SupervisorJob` 层级：**
  - 子协程失败不会取消父作用域和兄弟。受监督的 `launch` 若出现未处理的非取消异常，会直接走 `CoroutineExceptionHandler`（或线程未捕获异常处理器），所以测试里我们显式挂了 handler 来接收 `"weather unavailable"`，避免未捕获异常干扰其他用例。
  - `async` 的异常不会自动向上抛，而是留在 `Deferred` 里，只有 `await()` 时才抛出。如果既不 `await()` 也不做其他处理，这个异常可能被静默丢掉，所以并发返回结果时仍要逐个 `await()`，并像 `recordCard` 那样在 `await()` 处区分调用方取消与单卡局部取消/超时，把后者转成显式结果。
  - 注意：`supervisorScope` 只隔离“子协程内部”的失败。如果 `supervisorScope` 块内的代码不捕获 `await()` 抛出的失败，让异常直接从块体逃出，它仍会取消其余尚未完成的子任务并重抛；`recordCard` 在 `await()` 处捕获局部失败，正是为了避免这种情况。

实践建议：不需要返回值、只是触发副作用的并发任务用 `launch`，并在子协程内部兜住业务异常；需要并发拆解并汇总结果时用 `async` + `await()`；允许局部降级的场景用 `supervisorScope`，同时确保每条失败路径都有明确去处（结果对象或 handler）。

### Q3：为什么说协程不是“轻量线程”，而是“可挂起的状态机（CPS / Continuation）”？

因为 Kotlin 协程在 JVM 上的实现不是“给每个协程分配一个线程栈”，而是**编译器改写 + 堆上的状态对象**：

1. **CPS 变换与隐藏参数**：每个 `suspend` 函数编译后都会多出一个隐藏参数 `Continuation<T>`（可以理解为“回调 + 上下文”），返回值在 JVM 上通常是 `Object`：要么是最终结果，要么是特殊哨兵 `COROUTINE_SUSPENDED`，表示“我挂起了，稍后通过 Continuation 恢复”。
2. **状态机与标签**：编译器把挂起函数体改写成类似 `switch (label)` 的状态机。每个挂起点（`delay`、`await()`、`suspendCancellableCoroutine` 等）对应一个 `label`；跨挂起点还要用到的局部变量会被提升成生成类的字段，保存在 `ContinuationImpl` 对象里。
3. **挂起不是阻塞线程**：执行到真正会挂起的点时，函数返回 `COROUTINE_SUSPENDED` 并沿调用栈一层层返回，底层线程立刻被释放去做别的任务；稍后由恢复方调用 `Continuation.resumeWith(结果)`。如果续体上下文带有 `CoroutineDispatcher`（如 `Dispatchers.Default`、`Dispatchers.IO`）或测试调度器，恢复时会先检查 `isDispatchNeeded()`：**只有需要派发时**才调用 `dispatch` 投递到目标线程；不需要派发时（例如 `Dispatchers.Unconfined` 或自定义 `isDispatchNeeded()` 返回 `false` 的调度器），直接在恢复调用发生的当前线程调用 `resumeWith`，驱动状态机的 `invokeSuspend` 从保存的 `label` 继续执行。

对比 Go 的 `goroutine`：goroutine 是 Go 运行时管理的 M:N 并发执行单元，有自己的可增长栈（初始约 2KB）和运行时的栈切换、抢占调度；Kotlin JVM 协程没有独立栈，挂起时只是堆上的一个 `Continuation` 状态机对象，恢复时按需派发到线程池（无需派发时也可在当前线程直接恢复），因此十万级并发挂起协程的内存成本仍然很低（而一个 JVM 线程栈通常是几百 KB 起步）。

代价也要认清：Kotlin 协程是**协作式**的，只有在挂起点（例如 `delay`、`yield()`）才可能让出执行权；`ensureActive()` 只是同步检查取消状态，不会挂起或让出线程，但能在非挂起代码里立刻抛出 `CancellationException`（适合在 CPU 密集循环里定期检查）。在协程里写 CPU 死循环且不检查取消不会自动被抢占，调用 `Thread.sleep` 或阻塞 JDBC 也会把底层线程卡住（这类阻塞 I/O 应放到 `Dispatchers.IO`，必要时用 `runInterruptible`）。理解“状态机 + 调度器 + 协作取消”之后，`CancellationException` 为什么会在挂起点或 `ensureActive()` 检查点出现、为什么 `NonCancellable` 能救回 `finally` 里的清理，就都顺理成章了。

## 5. 5 分钟手痒小挑战

改几行代码，亲眼看到测试从绿变红再变绿。所有修改都在 `labs/01-coroutines-structured-concurrency/src/main/kotlin/com/androidlab/lab01/CoroutineExperiments.kt`，改完执行：

```bash
./gradlew --no-daemon --console=plain :labs/01-coroutines-structured-concurrency:test
```

**挑战 A：拿掉 `NonCancellable`，看清理被取消。**

把 `runCancellationAwareWorker` 的 `finally` 从：

```kotlin
withContext(NonCancellable) {
    delay(CLEANUP_DELAY_MS)
    events += "cleanup-finished"
}
```

临时改成：

```kotlin
delay(CLEANUP_DELAY_MS)
events += "cleanup-finished"
```

再跑测试。观察 `cancellation - rethrowing and NonCancellable cleanup stops work and finishes cleanup()` 失败：实际收到的事件少了 `cleanup-finished`（只剩 `[work-1, cancellation-rethrown]`），因为 `finally` 执行时协程已被取消，`delay` 立刻抛 `CancellationException`。看完把 `withContext(NonCancellable)` 恢复回去。

**挑战 B：把 `supervisorScope` 换成 `coroutineScope`，看一张卡片拖垮全局。**

把 `loadDashboardIsolated` 的 `supervisorScope {` 临时改成 `coroutineScope {`（`coroutineScope` 已经在文件顶部导入，不用改 import）。

再跑测试。观察 `fault isolation - supervisorScope keeps healthy cards when one card fails()` 失败：这次不是返回局部结果，而是 `weather` 的 `IllegalStateException("weather unavailable")` 直接取消 `feed` 和 `recommendations` 并向外抛出，`coroutineScope` 的 fail-fast 语义立刻显形。看完恢复 `supervisorScope`。

**加餐挑战 C：在 Bad 用例里先重抛 `CancellationException`。**

在 `runCancellationSwallowingWorker` 的 `catch (e: Exception)` 之前插入：

```kotlin
catch (e: CancellationException) {
    events += "cancellation-rethrown"
    throw e
}
```

再跑测试。观察 `cancellation - catch Exception swallows CancellationException and keeps running()` 失败：事件列表不再出现 `swallowed:CancellationException` 和 `zombie-finished`，因为取消已经正常穿透出去。把这行删掉即可回到原实验。
