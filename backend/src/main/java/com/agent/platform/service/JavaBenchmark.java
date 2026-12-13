package com.agent.platform.service;

import java.util.List;

/**
 * Curated 24-case Java / Spring / MySQL / Redis / JVM / RAG evaluation benchmark.
 * Each referenceAnswer is 90-140 chars with a globally unique expectedKeyword so that
 * chunking produces 24 distinct passages for meaningful Top-5 Vector vs Keyword vs Hybrid RRF comparison.
 */
public final class JavaBenchmark {

    public record CaseSpec(String query, String expectedKeyword, String referenceAnswer) {
    }

    private JavaBenchmark() {
    }

    public static List<CaseSpec> cases() {
        return List.of(
                new CaseSpec(
                        "动态数组默认初始容量和扩容倍数分别是多少？",
                        "1.5 倍扩容",
                        "ArrayList 底层维护 Object[] 连续内存区域，无参构造延迟分配默认容量 10，元素写满时通过右移位运算执行 1.5 倍扩容，并调用 Arrays.copyOf 迁移旧元素；提前估算容量能减少多次数组拷贝开销。"
                ),
                new CaseSpec(
                        "快速失败迭代器并发修改时会触发什么异常？",
                        "ConcurrentModificationException",
                        "集合迭代器内部校验 modCount 与 expectedModCount 是否一致，遍历期间若其他线程直接增删结构就会立即抛出 ConcurrentModificationException；高并发读多写少场景可换用 CopyOnWriteArrayList。"
                ),
                new CaseSpec(
                        "散列表链表过长在什么条件下会演变为树结构？",
                        "TREEIFY_THRESHOLD",
                        "JDK 8 的 HashMap 默认初始桶数 16 且负载因子 0.75，当单个桶内节点达到 TREEIFY_THRESHOLD 阈值 8 且数组总长度不小于 64 时转为红黑树，从而将最坏查找复杂度优化为对数级别。"
                ),
                new CaseSpec(
                        "JDK 8 并发哈希表如何降低锁竞争提升吞吐量？",
                        "桶头节点加锁",
                        "ConcurrentHashMap 在 JDK 8 放弃分段锁设计，改为对空槽位使用 CAS 无锁插入，发生哈希冲突时仅对单个桶头节点加锁，配合 volatile 读保证可见性，大幅减少多线程写入冲突。"
                ),
                new CaseSpec(
                        "线程池核心参数中拒绝策略有哪些常见内置实现？",
                        "CallerRunsPolicy",
                        "ThreadPoolExecutor 在工作队列已满且达到最大线程数时触发拒绝机制，内置 AbortPolicy 抛异常、DiscardPolicy 静默丢弃、DiscardOldestPolicy 淘汰队首，以及让调用方亲自执行的 CallerRunsPolicy。"
                ),
                new CaseSpec(
                        "线程局部变量为什么在线程池复用下容易引发内存泄漏？",
                        "WeakReference",
                        "ThreadLocalMap 的 Entry 键通过 WeakReference 指向所属实例，但对应值仍是强引用；一旦业务线程长期存活复用且未及时调用 remove 方法，残留条目就会持续占用堆空间造成泄漏。"
                ),
                new CaseSpec(
                        "AQS 同步器底层依赖哪两个核心数据结构协调线程？",
                        "CLH 双向队列",
                        "AbstractQueuedSynchronizer 借助 volatile 整型 state 表示资源可用状态，并用基于变体 CLH 双向队列的等待链表挂起抢锁失败的线程，通过 LockSupport.park 与 unpark 完成精准阻塞与唤醒。"
                ),
                new CaseSpec(
                        "JVM 垃圾回收器 G1 相比传统分代收集器有什么特点？",
                        "Region 网格划分",
                        "G1 收集器打破固定连续的新生代与老年代物理边界，将整个堆按等大小做 Region 网格划分，结合 Remembered Set 追踪跨区引用，并按 MaxGCPauseMillis 目标优先回收垃圾比例最高的区块。"
                ),
                new CaseSpec(
                        "类加载双亲委派模型的核心作用与典型打破场景是什么？",
                        "SPI 服务发现",
                        "ClassLoader 加载字节码时优先向上递归委派给父类执行，防止核心库被恶意篡改及重复定义；而 JDBC 驱动借助线程上下文加载器实现 SPI 服务发现，是官方打破该委派链条的典型案例。"
                ),
                new CaseSpec(
                        "Java 21 虚拟线程如何支撑百万级高并发 IO 任务？",
                        "Carrier 载体线程",
                        "Project Loom 引入的轻量级协程由 JVM 用户态调度器挂载到少量平台 Carrier 载体线程运行，遇到网络或磁盘阻塞会自动卸载栈帧释放底层内核线程，使阻塞式代码获得接近反应式的并发能力。"
                ),
                new CaseSpec(
                        "Spring 声明式事务在哪些常见编码姿势下会悄悄失效？",
                        "同类自调用绕过代理",
                        "基于 AOP 动态代理的 @Transactional 要求目标方法为 public 且必须经过外部代理对象触发；若出现同类自调用绕过代理、方法内部吞掉异常或抛出受检异常未声明 rollbackFor，都会导致回滚失效。"
                ),
                new CaseSpec(
                        "Spring Bean 发生单例构造或属性循环依赖时如何化解？",
                        "三级缓存提前曝光",
                        "DefaultSingletonBeanRegistry 依靠 singletonObjects、earlySingletonObjects 与 singletonFactories 实现三级缓存提前曝光，允许属性注入阶段拿到尚未初始化完毕的代理引用，但构造器循环依赖仍会报错。"
                ),
                new CaseSpec(
                        "InnoDB 存储引擎为什么优先使用自增主键而不是随机 UUID？",
                        "聚簇索引页分裂",
                        "InnoDB 表数据按主键顺序紧凑存放在 B+ 树叶子节点中，顺序递增插入只需追加到末尾数据页；而无序随机值写入会频繁打乱物理排序，引发大量聚簇索引页分裂与磁盘碎片，显著拖慢写入性能。"
                ),
                new CaseSpec(
                        "MySQL 联合索引查询时为什么必须遵守特定字段顺序？",
                        "最左前缀匹配",
                        "组合索引按声明字段依次在 B+ 树节点排序，查询条件只有满足最左前缀匹配才能高效走索引树定位；一旦跳过首列或在中间列使用范围符号，后续字段将无法继续利用索引有序性过滤。"
                ),
                new CaseSpec(
                        "MySQL 的 MVCC 多版本并发控制靠哪些组件实现快照读？",
                        "ReadView 视图",
                        "InnoDB 每行记录隐含事务号与回滚指针，配合 undo log 形成历史版本链；执行普通快照读时按事务隔离级别生成 ReadView 视图，比对活跃事务列表即可无锁判断当前行版本是否可见。"
                ),
                new CaseSpec(
                        "MySQL 事务崩溃恢复时如何保证 redo log 与 binlog 数据一致？",
                        "两阶段提交协议",
                        "执行器写事务时先把 redo log 置为 prepare 状态，接着落盘 binlog，最后将 redo log 标记 commit；这套两阶段提交协议确保宕机重启后主库存储引擎与从库复制日志保持严格一致。"
                ),
                new CaseSpec(
                        "Redis 面对大量请求查询不存在数据时如何防范缓存穿透？",
                        "布隆过滤器拦截",
                        "恶意流量持续请求库里根本不存在的主键会击穿缓存直打数据库，工程上可在入口部署布隆过滤器拦截非法 ID，并对合法但查无结果的键写入短 TTL 空值占位，双重阻断数据库雪崩。"
                ),
                new CaseSpec(
                        "Redis 热点键瞬间过期引发缓存击穿有哪些经典应对手段？",
                        "逻辑过期异步重建",
                        "当超高并发访问的单一热点数据到期失效，大量线程同时回源会压垮存储层；常见方案包括用互斥锁限制单线程重构，或采用永不过期配合逻辑过期异步重建，先返回旧值再后台刷新缓存。"
                ),
                new CaseSpec(
                        "Redis 持久化方案 RDB 与 AOF 在恢复速度和丢失窗口上如何权衡？",
                        "混合持久化格式",
                        "RDB 定时快照体积紧凑、重启加载极快但可能丢失最近几分钟写入，AOF 逐条追加命令安全性高却文件臃肿；开启 aof-use-rdb-preamble 混合持久化格式后，重写文件前半段存快照后半段存增量命令。"
                ),
                new CaseSpec(
                        "基于 Redis 实现分布式锁为什么需要校验唯一持有标识？",
                        "Lua 原子解锁脚本",
                        "客户端加锁时需写入随机 UUID 并设置租约超时，避免业务卡顿导致锁提前过期后误删其他节点刚获取的锁；释放锁必须把比对标识与删除指令封装进 Lua 原子解锁脚本中一次执行。"
                ),
                new CaseSpec(
                        "Qdrant 向量库采用 HNSW 图索引为何能实现毫秒级近似检索？",
                        "多层导航小世界图",
                        "HNSW 通过构建多层导航小世界图，检索时从稀疏顶层入口快速大步逼近目标区域，再逐层下沉至稠密底层做局部贪心精搜，在极高召回率前提下把海量高维向量的搜索复杂度压到对数级。"
                ),
                new CaseSpec(
                        "RAG 检索中为什么常把向量召回与关键词召回做 RRF 融合？",
                        "倒数排名融合",
                        "稠密向量擅长理解同义改写却容易遗漏精确型号或代码标识符，词法检索恰恰相反；采用倒数排名融合按排名位置加权累加，无需跨系统归一化异构分数即可让同时命中的片段稳居前列。"
                ),
                new CaseSpec(
                        "文档切片设置滑动重叠窗口主要解决知识库问答的什么痛点？",
                        "跨块语义断裂",
                        "按固定字数硬切长文常把因果论述或参数表格拦腰截断，导致单一片段信息残缺；引入相邻切片首尾重复区间能够有效缓解跨块语义断裂，让边界处的完整上下文同时保留在前后段落中。"
                ),
                new CaseSpec(
                        "高危智能体工具接入人工审批机制如何做到既安全又不阻塞全局？",
                        "CompletableFuture 挂起唤醒",
                        "ReAct 编排拦截器在独立工作线程检测到高危操作时，先向 SSE 前端推送交互式审批卡片，再用 CompletableFuture 挂起唤醒当前任务并设置超时保护，用户点击放行或拒绝后再恢复推理。"
                )
        );
    }
}
