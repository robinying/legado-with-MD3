# Legado 应用高收益优化评估报告

> **审查范围**：`:app`、`:modules:book`、`:modules:rhino`、`:baselineprofile` 全仓源码与构建配置  
> **审查方式**：`codebase-memory` 知识图谱结构分析（72,097 节点 / 540,939 边）+ 关键路径源码逐行核验  
> **日期**：2026-12-24

---

## 概述

当前仓库已完成大量高质量的现代化基础设施建设（例如 `AppConfigStore` 的内存快照 + Pending Overlay 状态机、Navigation 3 路由整合、Koin 显式网关绑定、Baseline Profile 闭环以及双产物 `core`/`comic` 分离）。在此基础上，本报告聚焦**对用户体验、性能、内存稳定性与工程研发效率提升最大**的瓶颈，筛选出 **6 大维度共 18 项实证优化点**。

最值得优先投入的三大方向为：

1. **消除冷启动与滑动热路径上的隐式主线程 I/O / SQLite 锁竞争**（`MainViewModel` 主线程同步 `DELETE`、`AppDatabase.onOpen` 每次冷启动 18+ 条无事务 SQL 与扫表、`CoverInterceptor` 主线程查盘、漫画主线程像素取色）。
2. **解除高频业务链路的结构性吞吐瓶颈**（`BookHelp` 缓存目录 O(N) 全遍历与全局 `@Synchronized` 锁、`SearchBook`/`ReadRecordSession` 等大表缺索引、`okHttpClient` 默认连接池过小与 100MB 全局缓存混用、`BookshelfViewModel.updateDispatcher` 限流器失效、`SearchBooksUseCase` N+1 查库与 Rhino 反复初始化标准库）。
3. **收口双图片框架与渲染/内存尖峰**（Coil 3 + Glide 双栈内存与 1GB 磁盘缓存并存、`AppScaffold` 多重离屏模糊录制、`ReaderPaginator` 逐字对象分配与全书计页数全量排版、`MangaImageEditor` 百兆瞬时内存峰值与 `manga-translation/` 无上限磁盘增长）。

---

## Top 10 高 ROI 优化清单

| 优先级 | 编号 | 优化项 | 核心位置 | 主要收益 | 改造复杂度 |
| :---: | :---: | :--- | :--- | :--- | :---: |
| **P0** | 1.1 | 修复冷启动主线程同步 Room `DELETE` 事务 | `MainViewModel.kt:50` / `BookDao.kt:1021` | 消除冷启动首帧主线程 SQLite 写锁阻塞与 ANR 风险 | 低 |
| **P0** | 1.2 | 精简 `AppDatabase.onOpen` 无事务 18+ SQL 并调优 WAL PRAGMA | `AppDatabase.kt:129-136, 343-496` | 显著缩短首次 DB 访问与冷启动耗时，减少全表扫描与 fsync | 低 |
| **P0** | 2.3 | 消除 `BookHelp` 一章一目录全遍历与 `isImageExist` 全局锁 | `BookHelp.kt:1038-1164` / `ContentProcessor.kt:102-131` | 大幅提升多章缓存书籍开书速度与并发图片加载吞吐 | 中 |
| **P0** | 2.1 | 为 `SearchBook`、`ReadRecordSession` 等大表补建索引并清理冗余索引 | `SearchBook.kt:21` / `ReadRecordSession.kt:10` 等 | 换源、换封面、阅读记录查询由全表扫描变为毫秒级索引命中 | 低 |
| **P0** | 3.1 | 调优 `okHttpClient` 连接池/全局并发并剥离全局 100MB 磁盘缓存 | `HttpHelper.kt:73-146` | 减少跨源重复 TCP/TLS 握手与磁盘缓存污染，同时保留单域防封兜底 | 低 |
| **P0** | 5.2 | 将 `CoverInterceptor` 主线程文件检查迁至 `Dispatchers.IO` | `CoverInterceptor.kt:162, 189-191` | 消除书架快速滚动（Fling）时的主线程磁盘 I/O 掉帧 | 低 |
| **P0** | 3.4 | 修复 `BookshelfViewModel.updateDispatcher` 每次访问重建限流器 | `BookshelfViewModel.kt:173-174` | 恢复书架刷新与自动缓存并发上限控制，避免网络/SQLite 拥堵 | 低 |
| **P1** | 4.3 | Rhino 复用冻结标准库原型 + 进程级 `CompiledScript` LRU 缓存 | `RhinoScriptEngine.kt:250` / `AnalyzeRule.kt:82, 829` | 显著降低书源 JS 规则执行开销，加速搜索/目录/正文解析 | 中 |
| **P1** | 5.1 | 收口 Glide 至 Coil 3 并显式配置双端缓存上限 | `appModule.kt:558` / `LegadoGlideModule.kt:41` | 消除双份内存缓存与 1GB Glide 磁盘缓存，降低 OOM 与包体 | 中 |
| **P1** | 6.1 | 拆分 `LocalAppUiConfiguration` + 抑制 `AppScaffold` 多重离屏模糊 | `LocalAppUiConfiguration.kt:12` / `AppScaffold.kt:111, 326` | 减少全树重组与 RenderThread 离屏重录，提升列表滚动帧率 | 中 |

---

## 一、冷启动与主线程阻塞

### 1.1 冷启动主线程同步执行 Room SQLite `DELETE` 事务（P0）
- **位置**：
  - `app/src/main/java/io/legado/app/ui/main/MainViewModel.kt:50`
  - `app/src/main/java/io/legado/app/data/repository/AppStartupRepository.kt:10-12`
  - `app/src/main/java/io/legado/app/data/dao/BookDao.kt:1021-1022`
  - `app/src/main/java/io/legado/app/data/AppDatabase.kt:135`
- **问题分析**：
  ```kotlin
  // MainViewModel.kt:50
  viewModelScope.launch { appStartupMaintenanceUseCase.deleteNotShelfBooks() }

  // AppStartupRepository.kt:10-12 -> BookDao.kt:1021 (非 suspend 函数)
  override suspend fun deleteNotShelfBooks() {
      appDatabase.bookDao.deleteNotShelfBook()
  }
  ```
  `viewModelScope.launch` 默认运行在 `Dispatchers.Main.immediate`，而 `BookDao.deleteNotShelfBook()` 不是 `suspend` 方法且仓库层未切换 `Dispatchers.IO`。由于 `AppDatabase` 开启了 `.allowMainThreadQueries()`，该 `DELETE` 事务会在 `MainActivity` 启动期**直接阻塞主线程**，并与 `App.onCreate()` 后台清理协程争夺 SQLite 写锁（首次冷启动还会连带在主线程触发 `AppDatabase.onOpen`），造成首帧卡顿甚至 ANR。
- **优化建议**：
  1. 将 `BookDao.deleteNotShelfBook()` 改为 `suspend fun`（或至少在 `AppStartupRepository.deleteNotShelfBooks()` 外包裹 `withContext(Dispatchers.IO)`）。
  2. 将此类非首屏必需的启动清理延迟到首帧渲染完成后执行。

---

### 1.2 `AppDatabase.onOpen` 每次冷启动无事务执行 18+ 条 SQL 与全表扫描（P0）
- **位置**：`app/src/main/java/io/legado/app/data/AppDatabase.kt:129-136, 343-496`
- **问题分析**：
  `dbCallback.onOpen()` 在**没有显式事务**的情况下，每次进程打开数据库都逐条执行：
  - 14 条 `INSERT INTO book_groups ... WHERE NOT EXISTS`
  - 4 条全表扫描 `UPDATE`（`book_sources`、`rssSources`、`httpTTS` 的 `loginUi = 'null'` / `concurrentRate is null` 历史清洗）
  - 1 次 `SELECT * FROM keyboardAssists ORDER BY serialNo`
  同时数据库未设置 WAL 写入优化 PRAGMA（`synchronous = NORMAL`、`temp_store = MEMORY`、`cache_size`）。对于拥有数千书源的重度用户，每次冷启动首次触达数据库都会触发全表扫描与多次独立隐式事务刷盘。
- **优化建议**：
  1. 将 `loginUi = 'null'` / `concurrentRate is null` 等一次性历史数据清洗迁入单次 `Migration`，从 `onOpen` 移除。
  2. 内置 `book_groups` 兜底写入合并进单一 `db.beginTransaction()` + `INSERT OR IGNORE`。
  3. 在 `onOpen` 启用 `PRAGMA synchronous = NORMAL; PRAGMA temp_store = MEMORY; PRAGMA cache_size = -8000;` 降低 WAL 写入刷盘开销。
  4. 分模块治理完同步主线程 DAO 调用后，在 Debug 构建关闭 `allowMainThreadQueries()` 作为防回归门禁。

---

### 1.3 `App.onCreate()` 主线程全图解码壁纸、同步 `initRhino()` 与冷启动后台 I/O 风暴（P1）
- **位置**：
  - `app/src/main/java/io/legado/app/App.kt:155-182`（壁纸取色）
  - `app/src/main/java/io/legado/app/App.kt:195, 360-372`（`initRhino()`）
  - `app/src/main/java/io/legado/app/App.kt:225-269`（启动期 10+ 项后台维护任务）
- **问题分析**：
  - **主线程无降采样解码壁纸**：自定义主题 `"12"` 且设置 `colorImage` 时，直接调用 `BitmapFactory.decodeFile(file.absolutePath)` 全分辨率解码原图后再缩放，12MP 照片会在主线程瞬时分配 ~48MB 内存并阻塞 100–300ms；且 `scaledBitmap` 未显式回收。
  - **主线程同步初始化 Rhino**：`initRhino()` 触发 `RhinoScriptEngine` `object init` 与 `RhinoTopLevel` 构建，即使用户仅浏览本地书架也会付出固定启动延迟。
  - **冷启动瞬间 I/O 风暴**：`App.kt:225-269` 在进程刚拉起时立刻并发/串联执行 `Cronet.preDownload()`、`cacheDao.clearDeadline()`、`searchBookDao.clearExpired()`、`RuleBigDataHelp.clearInvalid()`、`BookHelp.clearInvalidCache()`（查全库 `bookDao.all` + 扫缓存目录，且在 `MainActivity.onDestroy()` 还会重复执行）、`Backup.clearCache()`、`clearUnusedBackgrounds()`、`ThemeConfigStore.clearBg()`、`ChineseUtils.preLoad()`、`SourceHelp.adjustSortNumber()`、`AppWebDav.downloadAllBookProgress()`，与首帧绘制和书架加载激烈争夺 CPU、磁盘 I/O 与 SQLite 写锁。
- **优化建议**：
  1. **壁纸取色**：持久化提取后的 `seedColor: Int`（随壁纸路径与 `lastModified` 失效），冷启动零解码直接取色；重新提取时先 `inJustDecodeBounds = true` 计算 `inSampleSize` 降采样至 `<= 256px` 再解码，并在后台线程完成。
  2. **Rhino 懒初始化**：保留线程安全的一次性初始化守卫（确保在任意 `Context.enter()` 之前执行），将其移至 `Dispatchers.Default` 异步预热并在脚本执行入口 `await`，不再阻塞 `Application.onCreate()`。
  3. **维护任务分层**：首帧前仅保留通知渠道、日志与轻量状态初始化；各类过期缓存清理、目录清理、`adjustSortNumber`、WebDAV 进度同步延迟至首帧绘制后（`IdleHandler` 或延迟 2–3 秒，清理类任务按天节流）。

---

## 二、数据库与存储 I/O

### 2.1 高频大表缺失关键 `@Index`，同时存在与 `@PrimaryKey` 重复的冗余索引（P0）
- **位置**：
  - `app/src/main/java/io/legado/app/data/entities/SearchBook.kt:21-22` & `SearchBookDao.kt:19-66, 73`
  - `app/src/main/java/io/legado/app/data/entities/readRecord/ReadRecordSession.kt:10` & `ReadRecordDao.kt:140`
  - `app/src/main/java/io/legado/app/data/entities/readRecord/ReadRecordDetail.kt:6-9` & `ReadRecordDao.kt:42, 130`
  - `app/src/main/java/io/legado/app/data/entities/BookSource.kt:30-31`、`Cache.kt:7` & `CacheDao.kt:32`
- **问题分析**：
  - `searchBooks` 表常累积数万条全网搜索缓存，但缺失 `(name, author)` 和 `time` 索引，导致换源（`changeSourceByGroup`/`changeSourceSearch`）、换封面（`getEnableHasCover`）和过期清理（`delete from searchBooks where time < :time`）全部退化为全表扫描。
  - `readRecordSession` **零索引**，高频查询 `WHERE bookName = :bookName AND bookAuthor = :bookAuthor ORDER BY endTime DESC LIMIT 1` 每次都全表扫描 + `TEMP B-TREE` 排序。
  - `readRecordDetail` 按 `date` 聚合今日阅读时长无法命中 `(deviceId, bookName, bookAuthor, date)` 复合主键最左前缀。
  - `SearchBook(bookUrl)`、`BookSource(bookSourceUrl)`、`Cache(key)` 重复声明了与 `@PrimaryKey` 相同的唯一索引，增加写入放大与数据库体积。
- **优化建议**：
  通过一次数据库 `Migration` 删除上述主键重复索引，并补建：
  - `searchBooks`：`Index(["name", "author"])`、`Index(["time"])`
  - `readRecordSession`：`Index(["bookName", "bookAuthor", "endTime"])`
  - `readRecordDetail`：`Index(["date"])`
  - `book_sources`：`Index(["enabled", "customOrder"])`、`Index(["enabledExplore", "customOrder"])`
  - `caches`：`Index(["deadline"])`

---

### 2.2 `BookSourceDao` 同表 View 自连接双倍扫表 + `BookDao` 书架大文本投影（P2）
- **位置**：
  - `app/src/main/java/io/legado/app/data/dao/BookSourceDao.kt:25-33, 47-55`
  - `app/src/main/java/io/legado/app/data/dao/BookDao.kt:27-34, 150-183`
- **问题分析**：
  - `book_sources_part` 本身是 `book_sources` 的数据库 View，但 `BookSourceDao.flowSearch*` 写了 `from book_sources b join book_sources_part bp on b.bookSourceUrl = bp.bookSourceUrl`，导致搜索时对 `book_sources` 扫表两次并做 4 列 `%key%` 模糊匹配。
  - `BookDao` 书架列表查询每次都完整投影 `intro` 大文本字段，并内嵌对 `book_groups` 的标量子查询计算私密分组掩码；单本书更新阅读进度时触发整表 Flow 重查与大体积 CursorWindow 拷贝。
- **优化建议**：
  1. `BookSourceDao.flowSearch*` 直接从 `book_sources` 投影 `BookSourcePart` 对应列，消除与 View 的自连接。
  2. 书架查询在不需要展示简介的布局下剥离 `intro`（或 SQL 层 `substr(..., 1, 120)` 截断），并将私密分组掩码由上层 `bookGroupDao` Flow 组合后以参数传入。

---

### 2.3 `BookHelp` 一章一目录全遍历 + `isImageExist` 单例级 `@Synchronized` 全局锁（P0）
- **位置**：
  - `app/src/main/java/io/legado/app/help/book/BookHelp.kt:1038-1056, 1097-1102, 1144-1164`
  - `app/src/main/java/io/legado/app/help/book/ContentProcessor.kt:102-131`
  - `app/src/main/java/io/legado/app/model/ImageProvider.kt:148, 153`
  - `app/src/main/java/io/legado/app/help/glide/OkHttpStreamFetcher.kt:82, 113`
- **问题分析**：
  - 打开缓存了数千章的书籍时，`ContentProcessor.init -> upRemoveSameTitle()` 会立即调用 `BookHelp.getChapterFiles(book)`，对“一章一目录”执行数千次 `stat()` / `opendir()` / `readdir()`，仅为了筛出 `.nr` 文件，导致明显的开书卡顿。
  - 漫画或带插图章节中，每张未命中 256 项 LRU 或尚未下载的图片都会触发 `BookHelp.getImage(book, src)` 线性扫描全书所有章节目录；且 `ImageProvider` 先调 `getImage` 再调 `isImageExist`，而 `isImageExist` 带有 `BookHelp` 对象级 `@Synchronized`，使所有并发图片线程串行排队等待磁盘扫目录。
- **优化建议**：
  1. `ContentProcessor.upRemoveSameTitle()` 改为单文件清单或按当前加载章节懒判断对应 `.nr` 文件，消除开书全目录遍历。
  2. 为 `BookHelp.getImage(book, src)` 引入 miss 负缓存或按书内存索引，移除 `isImageExist` 的全局 `@Synchronized` 锁；在调用侧复用单次定位结果，尽可能传入 `BookChapter` 走直达路径。

---

### 2.4 `BookHelp.saveText` 逐章独立写事务 + `RuleBigDataHelp` 零缓存同步小文件 I/O（P1）
- **位置**：
  - `app/src/main/java/io/legado/app/help/book/BookHelp.kt:308, 396-405, 413-418`
  - `app/src/main/java/io/legado/app/help/RuleBigDataHelp.kt:55-115`
- **问题分析**：
  - 离线缓存批量下载数千章时，每缓存一章就执行一次 `bookChapterDao.update(bookChapter)`（单独 SQLite 写事务 + fsync + `chapters` 表 Flow 失效），明显拖慢下载吞吐并加重闪存写入负担。
  - `RuleBigDataHelp.getBookVariable` / `putBookVariable` 没有任何内存缓存，复杂书源在 JS 规则中高频读写变量时会反复做双 MD5 + `File.exists()` + 同步 `readText()`。
- **优化建议**：
  1. 复用 `BookChapterDao.updateWordCounts(updates: List<ChapterWordCountUpdate>)`（`BookChapterDao.kt:89`），将 `saveText` 的字数回写改为内存缓冲队列，按批次（如每 50 章或 1 秒）批量落库。
  2. 为 `RuleBigDataHelp` 增加有界 `LruCache`（同时缓存未命中标记），写入时更新缓存并异步合并落盘。

---

## 三、网络与并发调度

### 3.1 `okHttpClient` 连接池偏小 + 强制注入 HTTP/2 非法头 + 全局 100MB 缓存混用（P0）
- **位置**：
  - `app/src/main/java/io/legado/app/help/http/HttpHelper.kt:73-146, 169-172`
  - 参考：`app/src/main/java/io/legado/app/help/ConcurrentRateLimiter.kt:57-61`、`CronetInterceptor.kt:33`
- **问题分析**：
  - `okHttpClient` 未显式配置 `ConnectionPool` 与全局 `Dispatcher.maxRequests`，沿用 OkHttp 默认值 `maxIdleConnections = 5` 与 `maxRequests = 64`。全网搜书（跨数十上百个不同域名）与书架批量更新时，空闲连接频繁被驱逐，反复执行 TCP+TLS 握手，增加耗时与电耗。
  - **注意 `maxRequestsPerHost` 的防封约束**：虽然仓库已有书源级 `ConcurrentRateLimiter`，但对未配置 `concurrentRate`（为空或 `"0"`）的大量小说站/图床会直接放行；此时 OkHttp 默认的 `maxRequestsPerHost = 5` 实际承担了最后一道防封兜底，**不应盲目拉高到 16**，否则离线缓存或同源多书刷新时极易触发站点 `429`/`503`/CF 盾或临时封 IP。
  - 拦截器硬编码添加了 `Keep-Alive: 300` 与 `Connection: Keep-Alive` 逐跳头（违反 HTTP/2 规范，迫使 `CronetInterceptor` 额外移除）。
  - 标为封面用途的 100MB `http_cache` 直接挂在全局 `okHttpClient` 上，导致所有搜索、目录、正文响应都写入磁盘缓存，既浪费磁盘 I/O 又挤占封面缓存命中率。
- **优化建议**：
  1. 显式配置 `ConnectionPool(32, 5, TimeUnit.MINUTES)`（只保活空闲连接，零封控风险）与 `dispatcher.maxRequests = 128`（仅提升跨多域名并发，不增加单站频率）。
  2. **谨慎对待 `maxRequestsPerHost`**：通用 `okHttpClient`（小说正文/目录/搜索）**保持默认 `5`**（或最多对齐主流浏览器标准的 `6`）；仅对漫画/图片专用客户端 `okHttpClientManga` 在有需要时单独保守放宽至 `6–8`，切勿全局放宽至 16。
  3. 移除手动注入的 `Keep-Alive` / `Connection` 请求头，交由 OkHttp / Cronet 原生协议栈管理。
  4. 从通用 `okHttpClient` 移除 `.cache(cache)`，按需通过 `okHttpClient.newBuilder().cache(coverCache).build()` 派生封面专用客户端（共享同一连接池与调度器）。

---

### 3.2 业务模块新建独立 `OkHttpClient()` + `AnalyzeUrl.getClient()` 按请求重建（P2）
- **位置**：
  - `app/src/main/java/io/legado/app/data/repository/manga/translation/MangaCloudOcr.kt:39-47`
  - `app/src/main/java/io/legado/app/data/repository/ai/AiImageRepository.kt:23-28`
  - `app/src/main/java/io/legado/app/model/analyzeRule/AnalyzeUrl.kt:648-671`
  - `app/src/main/java/io/legado/app/help/http/HttpHelper.kt:195-237`
- **问题分析**：
  - `MangaCloudOcr` 与 `AiImageRepository` 默认 `OkHttpClient()` 新建了独立线程池与连接池，增加常驻线程/内存开销并丧失 TLS 会话复用。
  - `AnalyzeUrl.getClient()` 只要配置了 `readTimeout`/`callTimeout`/`dnsIp` 就每次请求执行 `newBuilder().build()`；`getProxyClient()` 每次现场编译 `Regex` 且 `proxyClientCache` 无容量上限。
- **优化建议**：
  1. 统一注入共享底座 `OkHttpClient` 并通过 `.newBuilder()` 派生超时配置，共享 `ConnectionPool` 与 `Dispatcher`。
  2. 将 `getProxyClient` 的正则提升为常量、缓存改为有界 `LruCache`，并对 `AnalyzeUrl.getClient()` 常见超时组合做轻量复用。

---

### 3.3 `SearchBooksUseCase` 启动期 N+1 查库风暴与单源同步落库/全桶重排（P1）
- **位置**：`app/src/main/java/io/legado/app/domain/usecase/SearchBooksUseCase.kt:86-98, 125-139, 281-283`
- **问题分析**：
  - 启动搜索时，对每个 `BookSourcePart` 并发 `async(Dispatchers.IO) { gateway.getBookSource(part.bookSourceUrl) }`：启用 500–2,000 个书源时会瞬间创建上千个协程执行 N+1 次单条 SQLite 查询，并把全部完整 `BookSource` 一次性拉入内存。
  - 搜索期间每完成 1 个书源就同步执行 `gateway.saveSearchBooks(result.books)` 写库 + `merger.merge()` 整桶 `sortBucket` + `emit(Progress)`，引起写锁竞争与结果页掉帧。
- **优化建议**：
  1. 改为在 `BookSourceDao` 中单条 SQL 筛选可搜索书源，或仅保留轻量 `BookSourcePart`，在 `flatMapMerge(concurrency)` 并发窗口内按需读取完整 `BookSource`。
  2. 将 `saveSearchBooks` 改为独立后台批量通道（如每 200ms 或 50 条合并为一次 SQLite 事务）；对 `merger` 结果按 100–150ms 节流合并后再统一排序并推送 UI。

---

### 3.4 `BookshelfViewModel.updateDispatcher` 限流失效 + `Coroutine.kt` 全局 `MainScope` 跳线程（P0 / P2）
- **位置**：
  - `app/src/main/java/io/legado/app/ui/main/bookshelf/BookshelfViewModel.kt:173-174, 1303, 1335, 1450, 1457`
  - `app/src/main/java/io/legado/app/help/coroutine/Coroutine.kt:36-46, 173-195`
- **问题分析**：
  ```kotlin
  // BookshelfViewModel.kt:173-174
  private val updateDispatcher: CoroutineDispatcher
      get() = Dispatchers.IO.limitedParallelism(updateConcurrency) // 每次访问都新建独立限流器！
  ```
  - 每次读取 `updateDispatcher` 都会创建新的 `LimitedDispatcher`，导致书架批量刷新目录、自动缓存等任务的并发上限完全失效，高并发下引发网络与 SQLite 争抢。
  - `Coroutine.kt` 默认在全局永不取消的 `MainScope()` 上启动任务，再切到 `Dispatchers.IO`，造成纯后台任务（如 `ReadBook.loadContent`）多余的主线程跳变，且 `catch (e: Throwable)` 会吞掉 `CancellationException` / `Error`。
- **优化建议**：
  1. **立即修复**：在 `BookshelfViewModel` 中缓存 `(concurrency, dispatcher)`，仅当 `updateConcurrency` 变化时重建，确保刷新与缓存共享同一并发预算。
  2. **渐进治理**：在 `Coroutine.kt` 中显式重抛 `CancellationException` 与 `Error`，并将纯后台调用逐步迁往结构化 IO 协程。

---

## 四、核心阅读器、排版与规则引擎

### 4.1 正文处理热路径：`ContentHelp` 循环内编译正则 + `ContentProcessor` 逐规则重复切分富文本（P1）
- **位置**：
  - `app/src/main/java/io/legado/app/help/book/ContentHelp.kt:23-29, 49, 63-71, 86-91, 103`
  - `app/src/main/java/io/legado/app/help/book/ContentProcessor.kt:269, 302-324`
- **问题分析**：
  - 开启自动分段（`reSegment`）时，`ContentHelp` 每章现场编译 13+ 个固定正则，且在段落 `for` 循环中每段编译一次 `[\u3000\\s]`；百段长章即触发百余次 `Pattern.compile()` 与大量短命对象分配。
  - `ContentProcessor` 每章无条件构造 `book.toSearchBook()`（即使没有任何 `@js:` 替换规则）；开启 `adaptSpecialStyle` 时，在 `getContentReplaceRules().forEach` 内每条规则都整章重新切分一次 `MixedContentSegments`。
- **优化建议**：
  1. 将 `ContentHelp` 全部静态正则提取为 `object` 级预编译常量，`split("\n".toRegex())` 改为 `split('\n')`。
  2. `replaceBook` 改为 `lazy`；启用 `adaptSpecialStyle` 时将 `MixedContentSegments` 切分外提至规则循环之外，整章仅切分与重组一次。

---

### 4.2 分页器热路径：`ReaderPaginator` 逐字堆分配、O(L²) 行宽回退与全书计页数走全量排版（P1）
- **位置**：
  - `app/src/main/java/io/legado/app/feature/reader/core/layout/ReaderPaginator.kt:659-676, 813-848`
  - `app/src/main/java/io/legado/app/model/ReadBook.kt:499-560`
- **问题分析**：
  - `occupiedWidth(until)` 在断行回退 `while` 循环中每次都从行首 `from` 重新累加字符宽度，形成 O(L²) 复杂度。
  - 每个字形都要分配 `ReaderMeasuredInlineItem.Text` → `ReaderElement.Text` + `ReaderRect`，5,000 字章节单次排版即分配 ~15,000 个对象；更严重的是 `ReadBook.paginateLocalBookPages` 为了后台统计本地书精确页数，会对整本本地书逐章走完整排版流程，仅取 `result.pages.size`，持续引发 GC 停顿。
- **优化建议**：
  1. `occupiedWidth` 改为进入循环前计算一次总宽，回退时 O(1) 递减。
  2. 为 `paginateLocalBookPages` 提供“仅计页数”的轻量快路径（复用断行计算，跳过 `ReaderElement`、`ReaderRect` 与 `pageText` 构造）。
  3. 中期评估将无高亮/无背景图/无 ruby 的同样式连续字符合并为行级 `TextRun`，将单页对象数降低一个数量级。

---

### 4.3 Rhino JS 引擎：反复重建 ES6 标准库 + `scriptCache` 未跨实例共享（P1）
- **位置**：
  - `modules/rhino/src/main/java/com/script/rhino/RhinoScriptEngine.kt:250-258`
  - `app/src/main/java/io/legado/app/model/analyzeRule/AnalyzeRule.kt:82-84, 829-849`
- **问题分析**：
  - 多数书源未定义 `jsLib`（`getShareScope` 为 `null`），而单个 `AnalyzeRule` 实例在一次搜索/目录/正文请求中 `evalJSCallCount` 通常不足 16 次，因此几乎每次 `evalJS` 都会调用 `cx.initStandardObjects()` 重建整套 ES6 标准对象与数百个内置函数。
  - `scriptCache`（上限 16）私有挂载在短生命周期的 `AnalyzeRule` 实例上，相同书源的规则脚本在每次换章或搜索时都被重复解析编译。
- **优化建议**：
  1. 在 `RhinoScriptEngine` 中预初始化一份 **sealed（只读冻结）共享标准库原型** `cx.initStandardObjects(null, true)` 作为 `bindings.prototype`（仅在脚本写入全局对象时按需降级新建），将单次 `evalJS` 初始化开销降至接近 0。
  2. 将 `scriptCache` 提升为进程级并发有界 LRU（例如容量 256），安全复用解释模式下的 `CompiledScript`。

---

## 五、图片双引擎、漫画内存与生命周期

### 5.1 Coil 3 与 Glide 双图片框架并存：双份内存缓存 + 1GB Glide 磁盘缓存（P1）
- **位置**：
  - `app/src/main/java/io/legado/app/di/appModule.kt:558-571`
  - `app/src/main/java/io/legado/app/help/glide/LegadoGlideModule.kt:41-50`
  - `app/src/main/java/io/legado/app/service/BaseReadAloudService.kt:331-334`、`AudioPlayService.kt:177-180`
- **问题分析**：
  - Coil 3 `ImageLoader` 未显式设置 `memoryCache` / `diskCache` 上限（默认占用 ~25% 最大堆 + 250MB 磁盘）；与此同时，Glide 在 `LegadoGlideModule` 中分配了独立的 `MemoryCache`、`AsyncRecycleBitmapPool` 和 **1GB** `InternalCacheDiskCacheFactory`。
  - 全仓在 `help/glide/` 之外仅剩 **11 个文件** 引用 Glide，但朗读/听书通知栏仅为了加载一张通知封面就唤醒了整套 Glide（且 `submit().get()` 未限制 `override` 尺寸、未调用 `clear`），导致进程同时常驻两套重量级图片缓存，叠加 `CoverFileCache (100MB)`、`MangaPreviewCache (256MB)` 和 `OkHttp Cache (100MB)` 共五套图片缓存。
- **优化建议**：
  1. **短期止血**：优先将 `BaseReadAloudService`、`AudioPlayService`、`ExportBookService`、`BookController` 迁至 Coil 3（并限制通知封面尺寸为 `256x256`）；为 Coil 3 显式配置内存上限（如 20%，低内存设备 15%），并先将 Glide 磁盘缓存从 1GB 降至 64MB、内存/BitmapPool 系数降至 `0.25`。
  2. **中期收口**：迁移剩余 7 个遗留 UI 调用点，彻底移除 Glide 全家桶与 `glide.ksp`，同时降低常驻内存、APK 体积与编译耗时。

---

### 5.2 `CoverInterceptor.intercept()` 在主线程执行同步磁盘 I/O（P0）
- **位置**：`app/src/main/java/io/legado/app/help/coil/CoverInterceptor.kt:162, 189-191`
- **问题分析**：
  Coil 3 的 `Interceptor.intercept()` 在 `Dispatchers.Main.immediate` 上调用。同一文件中其余网络/规则路径已包裹 `withContext(Dispatchers.IO)`，但 `isLocalCoverPath(data)`（`File(data).isFile`）、`CoverFileCache.read(data)`（`mkdirs()` + `length()`）与 `CoverFileCache.readByBookUrl(it)`（`.lnk` 文件 `exists()` + `readText()` + `length()`）仍在主线程直接执行，书架快速滚动时每张卡片都触发多次主线程磁盘 `stat`/`read`，造成明显掉帧。
- **优化建议**：
  1. 将上述三处本地/缓存查询统一放入单个 `withContext(Dispatchers.IO)` 块。
  2. 为 `CoverFileCache` 的 `bookUrl -> targetName` 别名映射增加轻量 `ConcurrentHashMap` 内存索引，避免重复读取 `.lnk` 小文件。

---

### 5.3 漫画阅读器与翻译：主线程像素遍历取色、条漫软件位图、百兆内存峰值与磁盘无上限膨胀（P1）
- **位置**：
  - `app/src/main/java/io/legado/app/ui/book/manga/MangaReaderScreen.kt:536-542, 1888-1897, 2300-2390`
  - `app/src/main/java/io/legado/app/help/coil/CoverInterceptor.kt:128`
  - `app/src/main/java/io/legado/app/data/repository/manga/translation/MangaImageEditor.kt:42-55`
  - `app/src/main/java/io/legado/app/data/repository/manga/translation/MangaTranslationRepository.kt:158, 390-400, 444-447`
- **问题分析**：
  - **主线程像素遍历取色**：`backgroundColorRequest` 在 Coil `listener.onSuccess`（主线程）中对最大 `256×1024` 位图执行数千次 `bitmap.getPixel()` 并装箱到临时列表，且未禁用 `memoryCachePolicy`，既造成翻页掉帧又污染内存缓存。
  - **条漫软件位图 + 6 屏预组合**：条漫强制 `allowHardware(false)`，配合前 4 后 2 共 6 屏 `LazyLayoutCacheWindow`，大幅拉高堆内存压力与 GC 频率。
  - **翻译重绘百兆瞬时峰值**：`MangaImageEditor.edit()` 无降采样直接解码最高 `4096×4096`（64MB）`edited` 位图，同时与 `input`、`bytes`、`output`（32MB+）并存于堆内存，瞬时峰值可达 100–140MB，中端机易 OOM。
  - **翻译产物目录无上限**：`filesDir/manga-translation/` 全程存储无损 PNG，强制重译/重排按 `System.nanoTime()` 生成新版本且不删除旧文件，也没有 LRU 上限清理，长期使用会悄悄占用数 GB 内部存储。
- **优化建议**：
  1. 边缘取色移至 `Dispatchers.Default` 结合 `imageLoader.execute(request)` 执行，设置 `memoryCachePolicy(CachePolicy.DISABLED)`，改用 `bitmap.getPixels()` 批量读入复用 `IntArray`。
  2. 条漫预览仅在真正需要落盘生成缩略图时使用软件位图，并按设备内存档位动态收窄预组合窗口（低内存设备前 2 后 1 屏）。
  3. `MangaImageEditor.edit()` 按目标 `input` 尺寸先算 `inSampleSize` 再解码，并尽早释放 `bytes`。
  4. 为 `filesDir/manga-translation/` 增加异步 LRU 容量上限（如 500MB–1GB，保留配置 JSON），重译/重排发布新版本后顺手清理旧代 PNG，并在删书时联动清理。

---

### 5.4 单例级内存泄漏与无界缓存隐患（P1）
- **位置**：
  - `app/src/main/java/io/legado/app/model/BookCover.kt:91-109`（`randomDrawableCache` 无上限常驻）
  - `app/src/main/java/io/legado/app/model/AudioPlay.kt:71, 495-505`（单例强引用 `activityContext`）
  - `app/src/main/java/io/legado/app/data/repository/manga/translation/MangaTranslationRepository.kt:116`（`books` Map 只增不减）
- **优化建议**：
  1. `BookCover.randomDrawableCache` 改为有界 `LruCache`（上限 8–12 张），并在 `Application.onTrimMemory` 清空。
  2. 移除 `AudioPlay.activityContext`，所有 `startService` 改用 `appCtx`（或 `serviceContext ?: appCtx`），彻底消除 Activity 泄漏风险。
  3. `MangaTranslationRepository.books` 改为按需回收或有界缓存。

---

## 六、Compose UI 渲染、构建与包体优化

### 6.1 `LocalAppUiConfiguration` 粗粒度广播 + `AppScaffold` 多重离屏模糊 + `BookshelfScreen` 列表项闭包不稳定（P1）
- **位置**：
  - `app/src/main/java/io/legado/app/ui/theme/LocalAppUiConfiguration.kt:12`、`AppUiConfiguration.kt:3-9`
  - `app/src/main/java/io/legado/app/ui/widget/components/AppScaffold.kt:111-183, 326-341`
  - `app/src/main/java/io/legado/app/ui/main/bookshelf/BookshelfScreen.kt:2093-2258`
- **问题分析**：
  - `LocalAppUiConfiguration`（全仓 86 处读取）将 `language`、`appShell`、`theme`、`cover` 打包在一个 `compositionLocalOf` 中，任一子项更新都会触发所有订阅节点重组。
  - Material 模式下同时开启模糊和液态玻璃顶栏时，`AppScaffold` 会同时叠加 `layerBackdrop(topBarContentBackdrop)` 与 `hazeSource(hazeState)`，滚动时每帧触发多次离屏 `GraphicsLayer` 重录与模糊采样，RenderThread 负载倍增。
  - `BookshelfScreen` 的 `itemsIndexed` 内多个回调直接捕获整个 `uiState`，导致刷新书架期间 `uiState.updatingBooks` 每次变化都会让视口内所有未变化的书籍卡片重新组合。
- **优化建议**：
  1. 将 `LocalAppUiConfiguration` 按变化频率拆分为细粒度 `CompositionLocal`（至少分离 `theme` / `cover` / `appShell`）。
  2. 在 `AppScaffold` 中强制单页**最多激活一种离屏采样源**（例如开启 `liquidGlassEnabled` 时自动关闭重复的 `hazeState` 或共用同一 Backdrop）。
  3. `BookshelfScreen` 改为直接传入 `isUpdating: Boolean`，并用 `remember(bookUrl)` 稳定化点击/长按/拖拽回调，避免捕获整个 `uiState`。

---

### 6.2 依赖冗余、R8 规则过宽、Baseline Profile 拆分与单测并行加速（P2）
- **位置**：
  - `app/build.gradle.kts:275, 305-310, 355-359, 379-413, 431-435`
  - `app/proguard-rules.pro:36, 61-125`、`gradle.properties:48, 57`
  - `baselineProfile/src/main/java/io/legado/baselineprofile/BaselineProfileGenerator.kt:64-103`
- **问题分析**：
  - **依赖膨胀**：除 Glide + Coil 3 双图片栈外，同时包含 5 套 Compose UI 引擎、4 套模糊/玻璃库、双导航栈（`navigation.compose` + `navigation3`）、M2 `compose.material` 与全量 `compose.materialIcons`，推高 APK 体积并使 Kotlin 编译堆需求高达 4GB。
  - **R8 裁剪受限**：`gradle.properties:48` 关闭了 `strictFullModeForKeepRules`，`proguard-rules.pro` 存在过时 `-optimizations` 及多条整包 `{*;}` 保留规则（`**.data.entities.**`、`org.jsoup.**`、`okhttp3.*`、`okio.*`、`com.jayway.jsonpath.*`），大幅限制 R8 类合并与内联优化。
  - **Startup Profile 偏大**：`BaselineProfileGenerator` 用 `includeInStartupProfile = true` 覆盖了完整阅读器翻页路径，使 `startup-prof.txt` 与 `baseline-prof.txt` 完全一致，拉大主 DEX 布局与首次安装 AOT 成本。
  - **单测全量串行**：`app/build.gradle.kts:431-435` 对**所有** `Test` 任务设置 `forkEvery = 1, maxParallelForks = 1`，使本无需 Looper 隔离的纯 JVM 单测也无法并行，显著拉长本地与 CI 回归时间。
- **优化建议**：
  1. 清理无引用的 `navigation.compose`、`compose.material`（M2）与全量 `compose.materialIcons`（改为按需矢量），并推进 Glide 下线。
  2. 移除无效 `-optimizations`，将 `okhttp3`/`okio`/`jsoup`/`data.entities` 的 `{*;}` 收敛为精准成员保留或 `@Keep` 注解，评估开启 R8 Full Mode。
  3. 将需要 Looper 隔离的 Robolectric/Compose 动画测试与纯 JVM 单测分任务运行，仅对前者保留 `forkEvery = 1, maxParallelForks = 1`，其余恢复多核并行。
  4. 后续升级 `androidx.benchmark` 或调整冷启动预热路径，将 `startup-prof.txt` 收敛回“冷启动到书架首帧”。

---

## 推荐分阶段落地路线

### Phase 1 — 低风险速赢（1–2 周，立竿见影）
- 修复 `MainViewModel` 主线程同步 `DELETE`（1.1）与 `BookshelfViewModel.updateDispatcher` 限流失效（3.4）。
- 精简 `AppDatabase.onOpen` + WAL PRAGMA 调优（1.2）+ 补建大表索引/删冗余索引（2.1）。
- 调优 `okHttpClient` 连接池与全局总并发、剥离全局 100MB 缓存，通用客户端保持 `maxRequestsPerHost` 默认上限以防封控（3.1）。
- 将 `CoverInterceptor` 查盘逻辑迁至 `Dispatchers.IO`（5.2），将漫画边缘取色移出主线程（5.3）。
- 预编译 `ContentHelp` 正则 + 惰性构造 `replaceBook`（4.1），修复 `AudioPlay.activityContext` 泄漏（5.4）。

### Phase 2 — 核心体验跃升（2–4 周）
- 改造 `BookHelp.getChapterFiles` / `getImage` / `isImageExist` 与 `saveText` 批量字数提交（2.3、2.4）。
- 优化 `App.onCreate()` 壁纸取色、Rhino 异步预热与冷启动维护任务分层（1.3）。
- Rhino 冻结标准库原型复用 + 全局 `CompiledScript` LRU（4.3）。
- `SearchBooksUseCase` 消除 N+1 查库并做批量落库与 UI 节流（3.3）。
- `ReaderPaginator` O(1) 行宽回退 + 全书计页数轻量快路径（4.2）。
- `MangaImageEditor` 降采样与 `manga-translation/` LRU 容量上限（5.3）。

### Phase 3 — 架构与资源瘦身（持续治理）
- 完成剩余 11 个文件的 Glide → Coil 3 迁移并下线 Glide 全家桶（5.1）。
- 拆分 `LocalAppUiConfiguration`、抑制 `AppScaffold` 多重离屏模糊、稳定化 `BookshelfScreen` 回调（6.1）。
- 收紧 ProGuard/R8 规则、清理冗余依赖、拆分纯 JVM 单测并行执行与 Baseline Profile（6.2）。

---

## 未覆盖范围与建议实测项

本报告基于静态代码与图谱分析完成，以下项目建议在落地优化前后通过实测数据建立量化基线：

1. **冷启动 TTID / TTFD**：使用 `:baselineprofile` 的 `StartupBenchmarks` 与 Perfetto 对比 Phase 1 前后的主线程耗时、SQLite 锁等待与 `App.onCreate()` 切片。
2. **主线程 I/O 回归门禁**：在 Debug 构建临时开启 `StrictMode.ThreadPolicy`（`detectDiskReads` / `detectDiskWrites`），结合书架滑动、开书、换源路径抓出潜在漏网之鱼。
3. **帧率与 GPU 负载**：在中端机开启 `adb shell dumpsys gfxinfo` 对比书架 Fling、Material 液态玻璃+模糊、条漫快速滑动的 P90/P99 帧时间。
4. **内存与 OOM 基线**：在 Android Studio Profiler 下实测开启朗读通知 + 浏览漫画 + 触发 AI 漫画翻译时的 Java Heap / Native Heap / Graphics 峰值。
5. **书源兼容性回归**：Rhino 冻结标准库原型与 `okHttpClient` 移除手动 `Keep-Alive` 头后，需针对一批典型复杂书源（含修改原型、自定义加密、HTTP/1.1 老站）做定向回归验证。
