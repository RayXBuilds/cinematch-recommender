# CineMatch 推荐算法与评估指南

[返回 README](../README.md) · [部署与执行](deployment.md) · [页面操作](usage.md)

2026-12-13 更新。当前使用 **可训练 ALS-WR + 内容偏好 + 邻域协同 + 平滑口碑**，默认返回最多 12 部电影。活动模型或有效个人评分不足时使用原混合推荐。满足条件时，下一次推荐将根据最新评分求解个人向量。

[模型数据准备、训练与版本管理](recommendation-models.md) · [本轮独立 ALS / 融合评估](recommendation-model-evaluation.md)。此前的 [基础混合评估](recommendation-evaluation.md) 和 [探索模式评估](recommendation-discovery-evaluation.md) 保留作为历史实验记录，不表示新模型在当前目录的线上效果。

全局模型使用独立线程训练，无需 Spark / Kafka。历史匿名评分保存于私有训练目录，通过经过校验的电影映射参与训练，不写入本站账号与评分表。

## 1. 请求与计算流程

[![当前混合推荐流程](diagrams/04-recommendation-flow.png)](diagrams/04-recommendation-flow.svg)

推荐页每组调用一次 `GET /api/recommendations/page`，同时返回 `picks`（电影、理由、探索标记、请求 ID 和模型信息）与 `status`（类型分布、模型覆盖及启用状态）。原有 `GET /api/recommendations` 仍返回推荐数组，`GET /api/recommendations/status` 仍可单独查询状态。两个推荐列表入口共用下列参数。

| 参数 | 默认值 | 可选值与作用 |
|---|---|---|
| `mode` | `balanced` | `balanced` 为当前默认精选；`explore` 为探索发现 |
| `genres` | 空 | 最多 3 种有效中文类型，逗号分隔，任一匹配即可 |
| `maxRuntime` | `0` | `0 / 90 / 120 / 180`；0 表示不限，其他值排除未知时长和超时长电影 |
| `exclude` | 空 | 最多 120 个正整数电影 ID，用于本页下一组临时排除 |

一次匿名请求示例（程序已启动）：

```sh
curl --fail --silent --show-error --get 'http://127.0.0.1:8080/api/recommendations' \
  --data-urlencode 'mode=explore' \
  --data-urlencode 'genres=科幻,动画' \
  --data-urlencode 'maxRuntime=120'
```

服务端按首页甄选优先、评分人数降序、电影 ID 升序召回最多 5,000 部公开电影。默认池额外读取一条判断是否超限，额外行不参与排序。若公开电影超过 5,000 部且本次指定了类型或片长，数据库先按这些条件筛选，再按相同次序取前 5,000 部。由此可以召回全站热门池之外的电影。匹配超过上限时仍会截断，未指定条件的请求沿用默认池。

排序前排除本人想看、看过、已评分、主动隐藏及请求临时排除的电影，再次校验类型和片长。任何个人排除项都不参与公共缓存。大库按条件召回会改变可选电影、类型权重与探索阈值。推荐页的 `mappedMovies` 统计本次候选和个人历史中可验证的模型映射，单独的状态接口使用默认池。

内容特征统计使用“召回电影 + 本人片单或评分涉及的电影”的去重并集，不只使用筛选后的候选。游客没有历史、长期偏好和邻居信号，可以通过本次类型筛选冷启动。

## 2. 内容特征与个人画像

每部电影形成稀疏向量 `v(i)`。类型、导演、国家按逗号、斜杠、顿号或竖线分词、去重；年代按年份除以 10 分组。每部电影的向量最后做 L2 归一化。

| 特征 | 归一化前权重 |
|---|---|
| 类型 g | `1 + 0.35 × ln((N + 1) / (df(g) + 1))` |
| 每位导演 | `0.85` |
| 每个国家 / 地区 | `0.15` |
| 年代 | `0.20` |

`N` 是上述并集电影数，`df(g)` 是包含类型 g 的电影数。低频类型权重较高。当前不分析简介文本，也没有使用文本嵌入或大语言模型。

用户对历史电影的信号权重：

| 行为 | 权重 |
|---|---:|
| 1 星 / 2 星 | −2 / −1 |
| 3 星 | 0 |
| 4 星 / 5 星 | +1 / +2 |
| 想看，尚未评分 | +0.45 |
| 看过，尚未评分 | +0.10 |

存在评分时，以评分权重为准，不再叠加片单状态。分别按权重绝对值累计正向向量 `p` 与负向向量 `n`；主动偏好的每个类型还向 `p` 对应维度增加 1.25。之后分别归一化 `p`、`n`。如果本次传入类型，使用本次类型替代长期类型偏好参与画像；历史评分信号仍保留。

```text
content(u, i) = dot(v(i), p(u)) − 0.80 × dot(v(i), n(u))
```

正向相似提升排序，低星电影的相似特征降低排序。三颗星是中性，但已评分电影仍被排除。“不再推荐”只排除该电影，不会被转换成对整个类型的负偏好；“下一组”也不写永久反馈。

## 3. 邻域协同过滤

本人少于 3 条评分或给出的星级全部相同时跳过邻居查询。其余情况下，数据库从与本人至少有两部共同评分的账号中，按共同评分数降序、账号 ID 升序召回最多 200 人，再按账号和电影 ID 升序取前 50,000 条评分。先在数据库里汇总每位邻居在该范围内的记录数及电影 ID 边界。最后一位邻居的历史可能仅部分入选，后续查询也遵守同一边界。

如果可参与计算的人数超过 40，且读取全部共同评分再补读最多 40 人的完整历史，按行数上限估算仍比直接读取更省，就先取共同评分，选出邻居后再取入选者的历史。其他情况下直接读取有效候选邻居在上述范围内的评分。两条路径共用以下规则。

1. 本人至少有 3 条评分，与该邻居至少有 3 部共同评分。
2. 在共同评分上计算 Pearson 相关；任一方评分无方差时不使用该邻居。
3. 用共同评分数 k 收缩相似度：`s(u,v) = Pearson(u,v) × k/(k+8)`。
4. 只保留 `s > 0.05` 的正相关邻居，取相似度最高的最多 40 位。

对电影 i，按邻居评分相对该邻居平均分的偏差聚合：

```text
neighbor(u, i) = clip(
  Σ[s(u,v) × (rating(v,i) − mean(v))] / (Σs(u,v) + 1.5),
  −1, +1
)
```

求和只包含对 i 有评分的入选邻居；至少两位入选邻居评价过 i 才使用该分支，否则记为 0。`mean(v)` 使用此次召回到的该邻居全部评分计算；Pearson 的均值仅使用共同评分部分。协同分可以为负，邻居评价不等于邻居都喜欢。

没有足够本站用户共同评分时，此分支自然为 0，仍可使用内容与口碑推荐。当前不是把 MovieLens 的历史用户直接当成本站邻居。

## 3.1 ALS-WR 模型与即时个人向量

对已观察到的显式评分最小化平方误差，并分别按每位用户 / 每部电影的评分数缩放 L2 正则项。交替固定电影向量 Y 求用户向量 X，再固定 X 求 Y；使用 Cholesky 求解正定正规方程，无显式求逆。默认 rank=16、iterations=15、regularization=0.1、seed=42。

持久化电影向量、参数与身份映射，不保存外部历史用户的向量。请求时仅取本人映射到当前模型的真实评分，至少 3 部时计算：

```text
x(u) = solve(sum(y(i)y(i)^T) + lambda × n(u) × I, sum(r(u,i)y(i)))
prediction(u,i) = clamp(dot(x(u), y(i)), 0.5, 5)
```

评分编辑或删除会改变下一次 fold-in；不必等待全局重训。用户向量不跨用户缓存。隐藏、片单状态和类型偏好影响融合与排除规则，不被伪造成 ALS 星级标签。无模型、有效评分不足、无映射或电影身份已变化时回到原分支。公式依据见 [Spark 官方 ALS-WR 文档](https://spark.apache.org/docs/4.1.1/ml-collaborative-filtering.html)，当前为独立 Java 实现。

## 4. 平滑口碑与最终相关分

外部参考分 r 为 0–10 分，参考评分人数 c 小于 0 时按 0 处理；固定先验为 7.5 分、1,000 份评分：

```text
quality(i) = ((r × c + 7.5 × 1000) / (c + 1000)) / 10
score(u, i) = 0.30 × quality(i) + 0.70 × content(u,i) + 0.65 × neighbor(u,i)
```

有效个人模型存在且该候选有身份映射时，在上述常规分上叠加：

```text
scoreWithModel(u,i) = score(u,i) + 0.45 × (prediction(u,i) − 3) / 2
```

权重 0.45 由独立验证阶段选定，测试结果与局限见 [模型评估](recommendation-model-evaluation.md)。未映射的候选不增加这一项，仍参与排序。`modelApplied` 表示这部电影实际叠加了模型分，`engine` / `modelVersion` 表示整次请求所用配置。预测星级是模型数值，不显示为匹配百分比。

对总评分数不超过 10 且有效映射评分至少 3 条的用户，默认精选在没有指定类型、时长时可以使用 [SparseRanking](../backend/src/main/java/com/cinematch/movie/SparseRanking.java)。只有 v2 模型有电影训练评分数。令 S 为候选中可预测且本人未评分的电影，n 为该片的训练评分数。多样性重排前，仅为 S 内的电影增加下式。

```text
delta(i) = 0.20 × (sqrt(n_i) − mean_{j∈S}(sqrt(n_j))) / sqrt(max_{j∈S}(n_j))
```

中心化避免给全部映射电影统一加分。S 在排除隐藏、已入片单和本批跳过的电影前计算，实际返回仍严格排除这些电影。S 少于两部、训练数量相同、使用旧模型或关闭开关时跳过修正。原始预测星级、探索模式、有筛选条件的排序均保持不变。权重选择、热门集中度和覆盖变化见[少量评分评估](recommendation-sparse-evaluation.md)。

另外提供默认关闭的[样本加权](recommendation-confidence-evaluation.md)，对有效训练人数少于 20 的电影按样本数及用户已映射的评分数缩减高于 3 星部分的 ALS 加分。原始模型预测、口碑、内容、邻居和上述数量修正均保留。排序和协同推荐理由采用同一调整值。

平滑用于减弱少量高分记录的影响。这里的评分和人数来自电影资料，本站个人星级不会实时改变它们；历史快照人数只是流行度代理。

如果用户**没有任何片单状态、没有评分，同时本次指定了类型**，采用较保守的冷启动公式：

```text
score(u, i) = 0.85 × quality(i) + 0.15 × content(u,i)
```

只有长期偏好、但没有本次类型时，仍走普通公式；完全无历史且无偏好时内容 / 协同分为 0，以口碑为排序基础，再进行下述重排。这些系数是排序权重，不是概率，不能解释为“匹配率”，也不要求相加为 1。

## 5. 多样性与探索发现

部署者可以单独开启[长尾推荐实验](recommendation-tail-evaluation.md)。符合条件的实验组只在第 12 位为参考分至少 7、评分人数至少 20 且低于热门分界的候选加 0.03 分，前 11 位与原精选一致。默认关闭，探索和带筛选的请求不分流。

逐个挑选最多 12 部：每轮优先考虑每位署名导演在已选结果中少于两部的候选，没有其他可选项时放宽。随后扣除与已选电影最大相似度的惩罚：

```text
adjusted(i) = score(i) − 0.08 × max(dot(v(i), v(j)))
                                      j 为已选电影
```

第一部没有相似度惩罚，分数相同按电影 ID 升序决定。MMR 重排按原始相关分从高到低扫描。已选电影增加时，最大相似度只会增加或保持不变。若剩余候选的相关分加上本轮可能的最高新颖度奖励仍低于当前最佳分，即可停止本轮扫描。上界相等时仍需比较电影 ID。只有可能入选的候选才补算与已选电影的相似度，最终入选时生成理由。

默认 `balanced` 没有专门的探索配额。`explore` 在第 2、4、6、8、10、12 位尝试从以下候选选择：

- 评分人数低于本次召回池的第 80 百分位阈值。阈值在个人排除和排序阶段的筛选之前计算。
- 至少 20 份评分，外部参考分至少 7/10。
- 原始相关分比本轮满足导演约束的最佳候选最多低 0.35。

探索位置还加上最多 0.08 的新颖度奖励：

```text
novelty(i) = 0.08 × (1 − ln(1+c(i)) / ln(1+maxCandidateCount))
```

没有合格探索候选时正常补位，因此不是保证六部小众电影。返回的 `exploration=true` 表示该位置实际执行了探索选择，并不表示所有长尾电影都带该标记。

测试代码保留“第 6、11 位探索、分差 0.18”的双名额实验。它在探索报告 JSON 中名为 `balanced`，**不是当前 API 的 `mode=balanced`**，没有对页面开放。这样保留默认行为，也能复现已做过的实验。

## 6. 推荐解释与交互反馈

对有模型预测且预测 >=3.5 星的电影，优先说明模型评分信号；其余推荐理由按顺序选择：协同分大于 0.15 时说明相似用户信号；否则在正向内容匹配时说明偏好类型或导演；无可用正向理由时使用口碑起点 / 尝试其他故事的文案。解释是对已用信号的简要说明，不是完整因果解释。

换一组时，前端把已展示的电影 ID 传给 `exclude`。当前页在内存中最多保留 120 部，服务端不持久化这些临时排除项。刷新页面、切换账号、模式或筛选条件会重新开始。

在推荐页评分、加入想看、隐藏或撤销隐藏后，页面只保留当前组之前的结果，移除已经评分或加入片单的电影，再用剩余电影的 ID 排除重复并重算当前组。回看保留的卡片时仍使用原来的 `requestId`，片单变化后的首次成功响应会同步观影指纹。当前组为空时回到前一个非空组，重试时沿用原排除范围。

详情页“相似电影”是另一条简单路径：按与当前影片的类型交集数量排序，再按参考分排序，最多返回 6 部。它不使用上述个人画像和协同分支，不能套用个性化推荐的评估结果。

观测按原混合 `hybrid-v2.1`、常规 ALS 融合 `als-v1:<模型 UUID>`、少量评分修正 `als-sparse-v2:<模型 UUID>` 分组。登录且开启观察时返回 `requestId`，卡片可见、点击或直接隐藏可计曝光。服务端按操作来源记录隐藏，并按最近曝光归因收藏和评分。游客不记录。自定义合集不参与偏好。详见[本站推荐观察与评估](recommendation-observation.md)。

## 7. 代码位置与运行成本

| 职责 | 实现 |
|---|---|
| 参数验证、身份解析和响应 | [RecommendationController.java](../backend/src/main/java/com/cinematch/movie/RecommendationController.java) |
| 个人数据快照、模型调用和观察记录 | [RecommendationReader.java](../backend/src/main/java/com/cinematch/movie/RecommendationReader.java)、[RecommendationApplicationService.java](../backend/src/main/java/com/cinematch/movie/RecommendationApplicationService.java) |
| 特征、画像、协同、冷启动和重排 | [RecommendationService.java](../backend/src/main/java/com/cinematch/movie/RecommendationService.java) |
| 电影候选、详情和相似电影 | [MovieMapper.java](../backend/src/main/java/com/cinematch/movie/MovieMapper.java)、[MovieController.java](../backend/src/main/java/com/cinematch/movie/MovieController.java)、[RelatedMovies.java](../backend/src/main/java/com/cinematch/movie/RelatedMovies.java) |
| 片单和评分摘要 | [LibraryMapper.java](../backend/src/main/java/com/cinematch/library/LibraryMapper.java) |
| 邻居召回与协同分 | [NeighborMapper.java](../backend/src/main/java/com/cinematch/movie/NeighborMapper.java)、[NeighborService.java](../backend/src/main/java/com/cinematch/movie/NeighborService.java) |
| 内容特征与公共候选快照 | [RecommendationFeatures.java](../backend/src/main/java/com/cinematch/movie/RecommendationFeatures.java) |
| ALS 训练、矩阵求解与个人 fold-in | [AlsModel.java](../backend/src/main/java/com/cinematch/recommender/AlsModel.java) |
| 训练源、快照、版本生命周期 | [TrainingData.java](../backend/src/main/java/com/cinematch/recommender/TrainingData.java)、[ModelRegistry.java](../backend/src/main/java/com/cinematch/recommender/ModelRegistry.java) |
| 真实口味分布与模型状态 | [RecommendationLab.vue](../frontend/src/components/RecommendationLab.vue) |
| 模式、筛选、批次与反馈界面 | [PicksView.vue](../frontend/src/views/PicksView.vue) |
| 排序规则回归 | [RecommendationTest.java](../backend/src/test/java/com/cinematch/RecommendationTest.java) |
| 数据切分、对照与指标输出 | [RecommendationEvaluationTest.java](../backend/src/test/java/com/cinematch/RecommendationEvaluationTest.java) |

公共候选缓存保留一个默认池和最多两个筛选池，有效期 5 分钟。片库变动提交后本机立即清空，其他实例通过共享版本同步。分词、内容向量和热度统计按电影完整内容及顺序复用，最多保留三份不可变快照，每份有效期 5 分钟。同一池的并发请求共用首次构建。个人历史包含池外电影或内容特征已变化的电影时，当前请求复用未变化的分词并重新计算并集权重。个人偏好、邻居评分与个性化推荐结果不跨用户缓存。性能和兼容性对照见 [验证记录](verification.md#2026-12-13-推荐召回与跨实例协调)。

精选和探索的公共首组各自按候选内容和顺序复用排序。缓存最多两个条目，5 分钟过期，相同键的并发请求只计算一次。仅在没有历史、偏好、隐藏、筛选、临时排除、模型预测、邻居分数或实验调整时使用。片库内容变化会生成不同的键，即使编号未变也会重新计算。缓存只包含电影、公共推荐理由和探索标记。每次请求独立生成状态和观察编号，游客和暂停观察的账号仍不产生观察记录。

[公共电影向量](../backend/src/main/java/com/cinematch/movie/CandidateVectors.java)将类型、导演、国家和年代映射为整数列。每行保存一部候选电影的非零特征，另存原始归一化顺序。两种遍历顺序可能不同，分别保留可以让归一化和内积的补偿求和与原实现逐项一致。每个请求只将正负偏好各映射一次。

历史包含候选池外的电影时，仍按去重后的并集计算类型权重。请求复用候选索引，在自己的数组中更新权重并归一化，按需为历史电影生成画像所需的映射。若历史与候选出现同编号不同资料，且该片仍可参与排序，则使用本次请求的资料重建索引。详见[大库验证记录](verification.md#2026-12-13-两万部电影与千条个人历史)。

多样性重排按候选行号计算相似度，直接匹配已选电影的稀疏特征。重排器按电影记录已比较的数量和最大相似度，只在该片仍有机会入选时补算缺少的比较。因导演限制暂时跳过的电影在限制放宽后仍会补算。

登录账号每次请求都会按登录名检查评分、片单和隐藏记录，同时读取类型偏好及观察开关。三类记录都为空时跳过后续个人查询，有偏好的账号仍按偏好排序。已有任一记录时，重新在一致快照内读取全部需要的个人状态，避免混用前一次检查时的偏好。

[个人信号查询](../backend/src/main/java/com/cinematch/movie/RecommendationHistory.java) 用一次 `UNION ALL` 读取偏好与观察开关、片单、评分摘要和隐藏编号。四个分支都只读取当前账号。片单和评分各自用 `ROW_NUMBER()` 按更新时间、电影编号倒序生成从 1 开始的序号。服务端按序号填充两个列表，即使数据库交错返回或打乱分支内行序也能恢复原顺序。偏好和隐藏集合不参与排序。方案对比见[验证记录](verification.md#2026-12-13-个人信号分支排序)。

每类信号独立保留，同一部电影可以同时有评分、片单状态和隐藏记录。评分和片单分别维持更新时间、电影编号倒序。推荐不取短评正文。邻居筛选与画像使用同一份评分摘要。完整片单的历史电影与邻居评分使用显式 MyBatis 构造参数映射，避免逐行匹配字段名。

推荐列表和推荐状态从当前账号的片单、评分两张表取电影编号，用 `UNION` 去重后再按主键读取电影资料，按编号升序返回。移出片单但保留评分的电影和已下架的历史电影仍会参与画像计算。[历史电影查询](../backend/src/main/java/com/cinematch/movie/RecommendationHistory.java) 通过 JDBC 直接读取 7 个字段，完整片单和响应中的候选电影继续使用全部字段。详见[历史电影字段验证](verification.md#2026-12-13-精简历史电影查询)。

| 使用位置 | 所需字段 |
|---|---|
| 内容向量 | 电影编号、年份、类型、导演、国家 |
| 口味分布 | 电影编号、类型 |
| ALS 身份校验 | 电影编号、年份、来源链接、片名 |

同一编号的历史电影与公共候选只比较年份、类型、导演和国家来决定能否复用内容向量。模型独立校验本次读取的历史资料，映射有来源链接时核对链接，否则核对片名。即使内容向量能复用，过期身份也无法通过校验。

没有片单和评分时，推荐列表跳过历史电影查询。选片引导只需查已评分和已隐藏的编号，想看片单中的未评分电影仍可入选。

ALS 活动模型按版本缓存。推荐列表和口味分布共用本次请求的评分摘要与模型快照。用户向量仅在实际推荐且满足条件时求解一次。展开观影指纹引导后才请求引导电影。单批返回的电影按原顺序一次写入观察表，曝光仍需单独上报。实测条件与结果见 [验证记录](verification.md#2026-12-13-推荐性能与接口监控)。

## 8. 评估与复现

[![公开目录导入与独立离线评估](diagrams/05-data-and-evaluation.png)](diagrams/05-data-and-evaluation.svg)

图中左侧公开目录服务应用，右侧 MovieLens 用于隔离训练与时间切分评估，下方为本站行为观察；训练时通过严格电影映射连接两个电影 ID 空间，外部用户不导入本站。图中的 923 部电影资料与引用海报现已随仓库保存，用 `bash scripts/dev.sh --catalog` 导入；不带该参数的空库仍只有 18 部种子样例。历史训练评分和已训练模型需按独立指南自行准备。图表源文件与维护方法见 [图表说明](diagrams/README.md)。

### 8.1 已有报告与结论

| 报告 | 回答的问题 | 结论与完整数据 |
|---|---|---|
| [样本加权评估](recommendation-confidence-evaluation.md) | 低样本电影的协同加分是否过大？ | 145 人历史回放中平均 NDCG@12 从 0.25641 到 0.25824，电影覆盖略降，默认关闭。 |
| [电影映射与长尾实验](recommendation-tail-evaluation.md) | 增加长尾片推荐位的代价如何？ | 两份数据的完整片库模拟中长尾占比都上升，映射子集的 NDCG 均有下降。保留实验开关，默认关闭。 |
| [少量评分评估](recommendation-sparse-evaluation.md) | 只提供 3、5 或 10 条评分时，电影的训练评分数有帮助吗？ | 90 部映射片上平均 NDCG@12 从 0.2600 到 0.3120，头部占比上升。923 部混合片库另测覆盖。 |
| [ALS 模型与融合评估](recommendation-model-evaluation.md) | 可训练模型能否改善原混合排序？ | 训练、验证和测试分离；有收益也有覆盖率代价，热门基线仍更高。 |
| [基础混合推荐评估](recommendation-evaluation.md) | 类型累加、内容分支、完整混合算法如何比较？ | 同一批 100 位用户，NDCG@12 从 0.0641 到 0.2239；但片库覆盖率从 7.21% 降至 5.49%。[JSON](recommendation-evaluation.json) |
| [探索模式评估与上线决策](recommendation-discovery-evaluation.md) | 增加小众曝光的代价是什么？ | 另一批 100 位用户，默认 / 探索 NDCG@12 为 0.2283 / 0.1720，长尾曝光为 10.83% / 50.75%；保留默认精选，探索由用户选择。[JSON](recommendation-discovery-evaluation.json) |

两轮用户不重叠，不将第二轮指标与第一轮直接计算提升。双探索名额也降低了留出排序指标，因此没有作为默认上线；增加长尾曝光不能称为“准确率全面提升”。

### 8.2 数据切分与指标含义

MovieLens 1M 的 1,000,209 条评分按全局时间切分：训练 800,168 条、测试 200,041 条，分界时间戳 `975768738`，同秒记录全部留在训练。候选为训练中出现的 3,662 部电影，排除本人训练期已评分电影；参考分、人数、画像和邻居仅来自训练记录。每位测试用户至少有 20 条训练评分和 5 部未来高分候选，测试期 4–5 星视为相关项。

第一轮从 843 位符合条件用户中以种子 `20261013` 抽取 100 位；第二轮先排除这 100 位，再从剩余 743 位以种子 `20261014` 抽取 100 位。每个实验内部在同一组用户、相同完整候选与排除规则上比较，不是仅对少量抽样负例排序。

| 指标 | 含义 |
|---|---|
| Precision@12 | 每份前 12 部推荐中，未来高分电影的比例，再对用户取平均 |
| Recall@12 | 找回的未来高分电影占该用户相关候选的比例，再对用户取平均 |
| NDCG@12 | 按排名折扣的命中得分，除以该用户理想排序得分，越接近 1 越好 |
| Hit Rate@12 | 至少命中一部未来高分电影的用户比例，不是每部电影的准确率 |
| 片库覆盖率 | 全部推荐出现的不同电影数 / 训练片库电影数 |
| 类型多样性 | 每份推荐中电影两两类型集合的平均 Jaccard 距离，再对用户取平均 |
| 长尾曝光 | 推荐位置中，评分人数低于训练片库第 80 百分位阈值的电影比例 |

报告还给出用户配对 bootstrap 的 NDCG 差值 95% 区间（2,000 次重采样、种子 42），记录匿名样本 ID、原文件 SHA-256 和运行耗时。耗时仅包含本机进程内排序，不含数据库 / 网络；固定执行顺序存在 JVM 预热影响，不能用于宣布探索模式更快或推算并发吞吐。

### 8.3 如何重新运行

准备已取得使用许可的 MovieLens 1M 本地目录，包含 `movies.dat` 和 `ratings.dat`；不需要 `users.dat`。支持官方 `::` 分隔格式和旧项目转换的逗号格式，电影标题按 ISO-8859-1 读取。原数据不随本仓库分发，使用官方文件与转换副本时 SHA-256 不同，比较时需保留实际数据来源。

在仓库根目录，先运行不需要 MovieLens 的规则与接口回归：

```sh
bash scripts/mvn.sh -Dtest=RecommendationTest,ApiIntegrationTest test
```

复现第一轮冻结基线与混合算法对照（替换真实绝对数据路径）：

```sh
bash scripts/mvn.sh -Dtest=RecommendationEvaluationTest \
  -Drecommendation.evaluation.data=/absolute/path/to/ml-1m test
```

输出 `backend/target/recommendation-evaluation.json`。第一轮使用测试目录冻结的 `BaselineRecommender` 与 `PreviousHybridRecommender`，不把后来的探索逻辑悄悄混入旧报告。

运行探索实验：

```sh
bash scripts/mvn.sh -Dtest=RecommendationEvaluationTest \
  -Drecommendation.evaluation.data=/absolute/path/to/ml-1m \
  -Drecommendation.evaluation.discovery=true test
```

输出 `backend/target/recommendation-discovery-evaluation.json`，对照为冻结版，实验分支调用当前排序器。未提供数据路径时这个大型测试自动跳过；“普通测试通过”不能解释为本轮已重新执行真实数据评估。评估不连接应用数据库，不读私人账号，不写电影、片单或评分。

更新算法时先保留旧报告，再记录新的代码版本、数据摘要、参数、样本种子和结果。确认 JSON 与结论一致后，人工更新独立 Markdown 报告；不要只覆盖数值或把不同样本的结果拼成一次实验。若反复根据同一留出集调参，应增加新的验证 / 测试划分，避免将已参与选择的样本当成全新证据。

## 9. 当前局限与后续验证方向

- MovieLens 较早，评估样本是有充分历史且测试期继续活跃的用户，不能等同于当前中文片库的线上满意度。
- 早期 MovieLens 实验缺少导演和国家信息。少量评分评估补充了本地电影元数据，仍缺少站内用户主动偏好、隐藏和邻居行为。
- 所有评估用户都有历史评分，因此新用户的 `0.85 / 0.15` 冷启动权重没有通过这批用户直接验证。
- 个人项目共同评分稀少时，协同贡献有限；积累本站真实交互后，应单独观察新用户、稀疏用户和活跃用户。
- 默认排序仍有跨用户结果集中问题。探索增加长尾曝光和覆盖率，但本轮类型多样性下降，应分别看各项指标。
- 已实现公共候选与内容特征缓存；扩大规模时仍需实测召回覆盖、数据库查询与并发延迟，再决定是否引入离线邻居 / 特征预计算。
