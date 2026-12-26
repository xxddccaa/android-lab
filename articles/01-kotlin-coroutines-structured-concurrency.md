# 01 · Kotlin 协程与结构化并发：从 Go 的 goroutine / errgroup 说起

> **配套可运行实验仓库**：[labs/01-coroutines-structured-concurrency](https://github.com/xxddccaa/android-lab/tree/main/labs/01-coroutines-structured-concurrency)（纯 JVM + `runTest` 虚拟时间，9 个单测 5 秒内全绿，零 `Thread.sleep`、零真机依赖）

---

## 一、一句话直觉：拿 Go 和 React 秒懂结构化并发

**结构化并发只做一件事：让协程的生命周期像函数调用栈一样严格嵌套。**

父作用域活着，子协程才有合法身份；父作用域取消，子协程级联退出；某个子协程挂了，是“拉着兄弟一起陪葬”还是“自己悄悄兜底”，完全由父节点的 `Job` 还是 `SupervisorJob` 说了算。

如果你写过 Go，直接按这张对照表就能把心智模型对齐 80%：

| 你熟悉的 Go | Kotlin 协程 | 一句话语义 |
| :--- | :--- | :--- |
| `go fn()` | `launch` / `async` | 启动一个并发子任务 |
| `context.WithCancel` + `ctx.Done()` | `Job` + 取消传播 | 父子生命周期与协作式取消信号 |
| `errgroup.WithContext(ctx)` | `coroutineScope` | **一损俱损**：任一子任务失败，取消所有兄弟并等待退出 |
| 各任务独立捕获错误、不互 cancel | `supervisorScope` / `SupervisorJob` | **局部隔离**：一个失败不拖垮兄弟 |
| `defer` 退出清理 | `try / finally` + `withContext(NonCancellable)` | 取消后的收尾清理 |

> **跨栈类比细节（避开两个常见误解）**
> 1. **Go 和 Kotlin 都是“协作式取消”，都不是 Linux `SIGKILL`**：`Job.cancel()` 和 `cancel()` 一样只是发信号，代码必须走到挂起点（`delay`、I/O）或显式检查 `ensureActive()` 才会停；写个不挂起的 CPU 死循环谁都停不掉。差别在于 Kotlin 把父子 `Job` 关系藏进了 `CoroutineScope`，不用像 Go 那样把 `ctx` 一路透传进每个函数参数里。
> 2. **如果你更熟 React**：`useEffect` 里手写 `AbortController` 清理副作用，在 Android 里就是把协程绑到对应的生命周期作用域——Activity 用 `lifecycleScope`，Fragment 视图更新用 `viewLifecycleOwner.lifecycleScope`（`onDestroyView` 即取消），需要跨屏幕旋转存活的数据拉取用 `viewModelScope`（`onCleared` 才取消）。至于“系统杀进程”，整个进程都没了，属于另一层面的恢复问题（后续 `SavedStateHandle` 会专门讲），不要和页面内泄漏混为一谈。

**为什么 Android 非要结构化并发不可？** 一句话：页面随时会被用户划走。一旦你在页面里随手用 `GlobalScope` 发起网络请求，用户退出页面后请求还活着——轻则**内存泄漏**（握着销毁的 View 放不开）、重则**过期回调覆盖新状态或直接崩溃**。

---

## 二、3 组「踩坑版 vs 正解版」真实实验

本节代码全部来自 [CoroutineExperiments.kt](https://github.com/xxddccaa/android-lab/blob/main/labs/01-coroutines-structured-concurrency/src/main/kotlin/com/androidlab/lab01/CoroutineExperiments.kt)，由 [CoroutineExperimentsTest.kt](https://github.com/xxddccaa/android-lab/blob/main/labs/01-coroutines-structured-concurrency/src/test/kotlin/com/androidlab/lab01/CoroutineExperimentsTest.kt) 用 `kotlinx-coroutines-test` 的虚拟时钟精确验证：

```bash
./gradlew --no-daemon --console=plain :labs:01-coroutines-structured-concurrency:test
```

### 实验 1：`GlobalScope` 偷跑泄漏 vs `coroutineScope` 自动回收

设想页面里有一个每 `100ms` 触发一次的心跳任务，页面在 `150ms` 时退出取消作用域。

```kotlin
// ❌ 踩坑版：GlobalScope 没有父 Job，父页面取消完全传不到它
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

// ✅ 正解版：绑定到调用方的 coroutineScope，父取消则自动级联取消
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

**实测结果对比**：
- **踩坑版**：`150ms` 取消 `parentScope` 时已打点 `[1]`；再往后推 `200ms`，心跳竟然继续涨成 `[1, 2, 3]`，且 `leakedJob.isActive == true`——如果不手动记下句柄清理，它就会一直偷跑泄漏。
- **正解版**：`150ms` 取消 `parentScope` 后再推 `200ms`，打点稳稳停在 `[1]`，`pageJob` 干净退出。

---

### 实验 2：`coroutineScope` 全军覆没 vs `supervisorScope` 局部隔离

设想首页并发拉取 3 张独立卡片：`feed`（100ms）、`weather`（50ms 抛异常）、`recommendations`（100ms）。

```kotlin
// ❌ 踩坑版：coroutineScope 是 Fail-Fast，天气接口挂了直接把信息流和推荐一起干掉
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

```kotlin
// ✅ 正解版：supervisorScope 阻断故障向上传播，单张卡片失败/超时只记入局部 errors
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
        // 关键细节：区分「外层调用方取消」与「单张卡片内部超时/取消」
        currentCoroutineContext().ensureActive()
        errors[name] = e.message ?: e::class.simpleName.orEmpty()
    } catch (e: Exception) {
        errors[name] = e.message ?: e::class.simpleName.orEmpty()
    }
}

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

**实测结果对比**：
- **踩坑版**：`weather` 在 `50ms` 一抛异常，`feed` 与 `recommendations` 立刻收到取消，整页直接崩溃抛出 `IllegalStateException`（注意：不需要等到 `await()` 才取消兄弟）。
- **正解版**：`cards` 完整拿到 `feed` 和 `recommendations`，只有 `errors["weather"]` 记录降级错误；并且单测同时验证了两个精妙边界——单卡 `withTimeout` 超时只记局部错误，而外层调用方主动取消时 `ensureActive()` 会立刻放行取消、三张卡全部干净退出。

> **一句话选型**：整页数据“要么全有、要么重来”的事务式加载用 `coroutineScope`；多卡片、允许局部降级的聚合页用 `supervisorScope`（或自带 `SupervisorJob` 的 `viewModelScope`）。

---

### 实验 3：`catch (e: Exception)` 误吞 `CancellationException` vs 重抛 + `NonCancellable` 清理

在 JVM 上，协程取消抛出的 `JobCancellationException` 是 `Exception` 的子类。很多老手也会顺手写个 `catch (e: Exception)`，结果把取消信号一起吞掉了。

```kotlin
// ❌ 踩坑版：catch (e: Exception) 吞掉 CancellationException，取消后仍在继续执行循环体
suspend fun runCancellationSwallowingWorker(events: MutableList<String>) {
    coroutineScope {
        val worker = launch {
            repeat(3) { index ->
                try {
                    delay(TICK_INTERVAL_MS)
                    events += "work-${index + 1}"
                } catch (e: Exception) {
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

// ✅ 正解版：遇到 CancellationException 立刻重抛；finally 中需要挂起清理时切 NonCancellable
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

**实测结果对比**：
- **踩坑版**：事件轨迹变成 `[work-1, swallowed:CancellationException, swallowed:CancellationException, zombie-finished]`。注意：吞掉异常**并不会让已经取消的 `Job` 复活**，真正危险的是你的后续逻辑（写库、发回调、或非挂起循环）在取消后还在继续跑！
- **正解版**：事件轨迹干净收敛为 `[work-1, cancellation-rethrown, cleanup-finished]`——取消立即生效，同时 `finally` 里的异步清理也没被跳过（提示：`NonCancellable` 只用来包极短的必要收尾并建议配超时，切忌滥用）。

### 实跑单测输出（9 / 9 PASSED）

```text
> Task :labs:01-coroutines-structured-concurrency:test

CoroutineExperimentsTest > leak - GlobalScope ticker keeps running after parent scope is cancelled() PASSED
CoroutineExperimentsTest > leak - coroutineScope ticker stops when parent scope is cancelled() PASSED
CoroutineExperimentsTest > fault isolation - coroutineScope cancels sibling cards when one card fails() PASSED
CoroutineExperimentsTest > fault isolation - supervisorScope keeps healthy cards when one card fails() PASSED
CoroutineExperimentsTest > fault isolation - SupervisorJob keeps siblings alive and routes failures to handler() PASSED
CoroutineExperimentsTest > fault isolation - single card timeout is recorded while caller stays active() PASSED
CoroutineExperimentsTest > fault isolation - caller cancellation propagates through loadDashboardIsolated() PASSED
CoroutineExperimentsTest > cancellation - catch Exception swallows CancellationException and keeps running() PASSED
CoroutineExperimentsTest > cancellation - rethrowing and NonCancellable cleanup stops work and finishes cleanup() PASSED

BUILD SUCCESSFUL in 5s (tests=9, failures=0, errors=0)
```

---

## 三、一张图看透取消传播与异常传播

记住一句话：**取消信号顺着父子树向下走；异常默认向上冲，撞到普通 `Job` 就全军覆没，撞到 `SupervisorJob` 就被截停。**

```mermaid
flowchart TB
    OUTER["外层 / 父作用域 cancel()"]
    OWNER["独立作用域所有者显式 cancel() / ViewModel onCleared()"]

    subgraph NORMAL["coroutineScope / 普通 Job（一损俱损）"]
        J1["父 Job"] --> A1["Child A"]
        J1 --> B1["Child B"]
        J1 --> C1["Child C（抛异常）"]
        C1 -- "1. 异常上抛" --> J1
        J1 -- "2. 级联取消兄弟" --> A1
        J1 -- "2. 级联取消兄弟" --> B1
    end

    subgraph SUPERVISED["supervisorScope / SupervisorJob(parent)（局部隔离）"]
        J2["SupervisorJob（有父）"] --> A2["Child A（继续跑）"]
        J2 --> B2["Child B（继续跑）"]
        J2 --> C2["Child C（抛异常）"]
        C2 -- "仅局部处理：await / ExceptionHandler" --> H2["不拖垮父与兄弟"]
    end

    subgraph INDEPENDENT["独立 CoroutineScope(SupervisorJob())（如 viewModelScope）"]
        J3["根 SupervisorJob（无父）"] --> A3["Child A"]
        J3 --> B3["Child B"]
    end

    OUTER -. "取消向下级联" .-> J1
    OUTER -. "取消向下级联" .-> J2
    OWNER -. "所有者退出才取消" .-> J3
```

> **看图防坑**：`SupervisorJob` 只挡**子协程失败向上冒泡**，不挡**父作用域取消向下级联**——前提是它真的挂在父 `Job` 下面（`supervisorScope` 或 `SupervisorJob(parent)`）；无父节点的独立 `CoroutineScope(SupervisorJob())` 不会随外层自动取消，只能等持有者自己调用 `cancel()`（如 `ViewModel` 销毁）。

---

## 四、3 个直击盲区的灵魂反问 Q&A

### Q1：Kotlin 标准库的 `runCatching` 会不会吞掉 `CancellationException`？
**会，而且是线上高频暗坑。**

`runCatching` 内部写的是 `catch (e: Throwable)`，会把 `CancellationException`（甚至 `OutOfMemoryError`）一起装进 `Result.failure`。一旦你在 `suspend` 函数里写 `runCatching { api.fetch() }`，取消信号就被当成普通业务报错吞掉了。

**正确姿势**：挂起代码里要么老老实实写 `try / catch` 先放行 `CancellationException`（必要时配合 `ensureActive()` 区分调用方取消与子任务超时），要么项目里封装一个先重抛 `CancellationException` 的 `runCatchingCancellable`。

### Q2：`launch` 和 `async` 的异常传播到底有什么区别？
把**「会不会取消父作用域」**和**「异常最终交给谁」**拆开看就不乱了：

- **在普通 `coroutineScope` 里**：无论 `launch` 还是 `async`，只要子协程抛未捕获的非取消异常，**都会立刻取消父 `Job` 和所有兄弟**，根本不等 `await()`。
- **在 `supervisorScope` / `SupervisorJob` 里**：失败不再波及兄弟，差别在于善后方式——
  - 受监督的 `launch` 失败会直接走 `CoroutineExceptionHandler`（没配就打到线程未捕获异常处理器）；
  - `async` 把异常暂存在 `Deferred` 里，等你调 `await()` 时再抛出来（如果没人 `await()`，这个异常会被静默丢掉！）。另外注意：如果 `supervisorScope` **块体自己**没接住 `await()` 抛出的异常，异常逃出块体时仍会取消其他还没跑完的子协程。

### Q3：为什么说 Kotlin 协程不是“轻量线程”，而是“可挂起的状态机”？
对比 Go 最清楚：Go 的 `goroutine` 是运行时调度的 M:N 并发单元，每个都有独立可增长栈（~2KB 起步）和抢占调度；而 Kotlin 协程在 JVM 上**没有独立栈**，纯靠编译器做 **CPS（Continuation-Passing Style）改写**：

1. 每个 `suspend` 函数都会多出一个隐藏的 `Continuation<T>` 参数，返回值要么是结果，要么是哨兵 `COROUTINE_SUSPENDED`；
2. 编译器把函数体按挂起点切成一个 `switch (label)` 状态机，跨挂起点要用的局部变量打包存在堆上的 `ContinuationImpl` 对象里；
3. 挂起时直接释放底层线程；恢复时检查调度器的 `isDispatchNeeded()`，需要切线程才派发到线程池，不需要就在当前线程顺手从保存的 `label` 继续往下跑。

所以挂起十万个协程几乎只占几份轻量堆对象内存；但也正因如此，**千万别在协程默认线程池里写 `Thread.sleep` 或阻塞 JDBC**——那是实打实卡死底层线程，阻塞 I/O 务必切 `Dispatchers.IO`。

---

## 五、5 分钟手痒小挑战

拉下仓库 [xxddccaa/android-lab](https://github.com/xxddccaa/android-lab)，改动 [CoroutineExperiments.kt](https://github.com/xxddccaa/android-lab/blob/main/labs/01-coroutines-structured-concurrency/src/main/kotlin/com/androidlab/lab01/CoroutineExperiments.kt) 里的 3 行代码再跑 `./gradlew :labs:01-coroutines-structured-concurrency:test`，亲眼看测试从绿变红再变绿：

1. **挑战 A（删掉 `NonCancellable`）**：把 `runCancellationAwareWorker` 里 `finally` 外的 `withContext(NonCancellable)` 拿掉，只留 `delay(CLEANUP_DELAY_MS)` → 看 `cleanup-finished` 直接消失（因为已取消态下任何挂起都会秒抛异常）。
2. **挑战 B（把 `supervisorScope` 改回 `coroutineScope`）**：改完重跑单测 → 亲眼看到 `weather` 挂掉如何一秒拖垮健康的 `feed` 和 `recommendations`。
3. **挑战 C（救活 Bad Worker）**：在 `runCancellationSwallowingWorker` 的 `catch (e: Exception)` 前加上 `catch (e: CancellationException) { throw e }` → 看僵尸任务瞬间乖乖停机。
