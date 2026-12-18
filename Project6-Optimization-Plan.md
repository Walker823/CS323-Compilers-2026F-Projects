# Project 6 优化总计划

以 project6 分支工作区为准。共启用 41 项（原有 18 项，A、B 组各 8 项，C 组 6 项，本轮 1 项），3 项长期研究，11 项暂缓复试。各项可以共用实现，编号不代表独立 Pass 数。

**本轮结果**　本轮保留 #49。相对前一版 40 项，原有 112 项的 IR 不变。新增 19 项中有 10 项命中，19 项整体两批加速比为 1.0503×、1.0474×。详见[A 组消融](tests/project6/ablation/PRIORITY.md)、[B 组消融](tests/project6/ablation/HOTSPOT.md)、[C 组消融](tests/project6/ablation/LOOPS.md)、[#49 消融](tests/project6/ablation/INDUCTION.md)与[本轮数据](tests/project6/ablation/induction.csv)。

沿用[分享计划](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998)的 1–25 号。#20 聚焦短定长循环，部分展开单列 #26。后续编号按合并后的方向分配，执行顺序看分组。

## Week 10–12 带来的补充

讲义中的整数语义、寻址与控制流给出了以下优化方向。A、B、C 三组均已完成消融。

| 讲义 | 结合当前实现看到的机会 |
|---|---|
| [Week 10 · 布尔值与整数转换](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w10-runtime-llvmir/#d-icmp-i1) | 已实现 #31，直接复用由 i1 扩展后又与 0 判不等或与 1 判相等的条件。只读全局量另看 #39。 |
| [Week 11 · 地址路径与内存值](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w11-translation/#22-gep) | 已实现同一基址下不重叠字段或常量下标的区分（#37）。合并连续寻址（#38）与拆分对象（#23）实测回退。 |
| [Week 12 · 控制流与布尔汇合](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w12-translation/#73) | 已实现比较规范化（#32）。短路结果直接汇合（#33）未保留。已能简化部分路径已知的判断（#36、#40）。 |

## 如何读表

按完成 Project 5、能读基础 LLVM IR 和 Java Visitor 的水平估计。理解看能否在答辩中解释原理及正确性，实现看基于当前架构独立完成并覆盖边界的难度。两列均为 1–5 级，1 最易，3 需要跟踪数据或控制流，5 涉及复杂证明或全局分析。

来源列中，W10–W12 对应网站讲义，C5、C6 对应课件。标有“推导”的条目是从相关原理延伸出的项目方案。已启用项的首个来源指向仓库实现，详见[现有优化与答辩指南](Project6-Optimizations.md)。

## 原有启用（18 项）

保留仓库的 18 项口径。复制传播由 SSA 值替换等步骤承担。同值 φ 简化归入第 10 项，块内地址复用归入第 14 项。

| 编号 | 方法 | 作用 | 理解 | 实现 | 来源 |
|---:|---|---|:---:|:---:|---|
| 1 | 常量折叠 | 编译时算出常量表达式，减少运行时运算。 | 1 | 2 | 算术 · C6 p.45 |
| 2 | 代数化简 | 消除加零、乘一等冗余运算，保留必须执行的副作用。 | 2 | 2 | 算术 · C6 p.45 |
| 3 | 代数抵消 | 识别同一值参与的加减抵消，缩短计算链。 | 2 | 2 | 算术 · C6 p.35、45 推导 |
| 4 | 乘以 −1 转取负 | 将两侧任一操作数为 `-1` 的乘法改为取负。保留 `x * 8` 等乘法以便内联。 | 2 | 2 | 算术 · C6 p.45 · [消融实验](tests/project6/ablation/README.md) |
| 5 | 常数除法与取余 | 用乘法、移位和符号修正降低有符号除余开销。 | 5 | 5 | 算术 · [W10 附录 A（语义）](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w10-runtime-llvmir/#a-sdivsrem) |
| 6 | 常量指数乘方 | 用平方求幂展开较小常量指数，减少运行库调用。 | 2 | 3 | 算术 · 运行库 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) |
| 7 | 条件表达式简化 | 比较结果直接用于条件跳转，省去整数转换。 | 2 | 2 | 生成 · [W12 §2](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w12-translation/#2-icmp-br) |
| 8 | 短路求值 | 条件已确定时跳过右侧表达式，保留 SPL 求值语义。 | 2 | 3 | 生成 · [W12 §7.1–7.2](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w12-translation/#71) |
| 9 | 简单循环条件优化 | 保留首次检查，把后续简单判断移至循环体末尾。 | 3 | 3 | 生成 · [W12 §4 推导](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w12-translation/#4-while-llvm-ir) |
| 10 | 控制流图简化 | 删除不可达块、绕过空跳转、合并直线块并化简同值 φ。 | 4 | 4 | 控制流 · C6 p.64–65 · [W12 §6.2](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w12-translation/#62-phi) |
| 11 | 递归函数出口合并 | 让多个返回路径共用出口，减少重复的返回处理。 | 3 | 3 | 控制流 · C5 p.14–18 推导 |
| 12 | 局部变量提升 Mem2Reg | 把合格局部整数和标量参数提升为 SSA 值，减少栈读写。 | 5 | 5 | 提升 · [W10 §7.3](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w10-runtime-llvmir/#73) · [W12 §6.5](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w12-translation/#65-alloca-phi) |
| 13 | 稀疏条件常量传播 SCCP | 沿可执行边传播常量，排除不可达路径对汇合值的干扰。 | 4 | 5 | 传播 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) |
| 14 | 公共子表达式消除 CSE | 复用支配当前位置的等价计算，地址计算限于块内。 | 3 | 4 | 优化器 · C6 p.35–43 |
| 15 | 死代码消除 DCE | 从必须保留的操作反向追踪依赖，删除无用计算。 | 3 | 3 | 优化器 · C6 p.44 |
| 16 | 基本块内存值复用 | 复用同址读取，直接转发刚写入的值。 | 3 | 3 | 优化器 · [W10 §5.1](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w10-runtime-llvmir/#51-llvm-ir) · [W11 §3](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w11-translation/#3) |
| 17 | 小函数内联 | 展开符合限制的单块短函数，减少调用并暴露化简机会。 | 3 | 3 | 生成 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · C5 p.14–18 推导 |
| 18 | 单基本块循环不变量外提 LICM | 将不变地址和安全的常数除余移出单块循环。 | 4 | 4 | 控制流 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · C6 p.32–33 推导 |

## A · 优先试验保留（8 项）

保留 #20、#26–32。#26 在本地测试中覆盖面最大。写入和表达式化简收益集中在少数用例，需结合程序特征判断。

| 编号 | 方法 | 作用 | 理解 | 实现 | 来源 |
|---:|---|---|:---:|:---:|---|
| 20 | 短定长循环完全展开 | 展开满足预算、确定执行 2～8 次的单块计数循环，去掉回边。 | 3 | 4 | 循环展开 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · 上轮 · [W12 §4、6.3 推导](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w12-translation/#4-while-llvm-ir) |
| 26 | 长循环部分展开 | 每组按原顺序执行四轮，减少判断。不能整除或上界动态时保留尾循环。 | 4 | 5 | 循环展开 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · 上轮 · [W12 §6.3 推导](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w12-translation/#63-phi) |
| 27 | 同值写回消除 | 内存已含同一值且期间未改变时，省去再次写回。 | 2 | 2 | 写入分析 · C6 p.58、63 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) |
| 28 | 被覆盖写入消除 | 同址两次写入之间没有可观察读取时，去掉前一次写入。 | 3 | 3 | 写入分析 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · 上轮 · [W11 §3 推导](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w11-translation/#3) |
| 29 | 只写对象消除 | 证明整个对象只写不读且地址不逃逸后，删除写入和无用寻址。 | 3 | 4 | 写入分析 · 上轮 · C6 p.44、58 推导 |
| 30 | 常量重结合 | 合并相邻加减或乘法中的常量，给折叠和强度削弱创造机会。 | 2 | 3 | 局部化简 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · 上轮 · C6 p.35、45 推导 |
| 31 | 布尔值往返转换消除 | 比较结果存为整数又被判零时，直接复用原布尔值。 | 2 | 2 | 局部化简 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · [W10 附录 D、F](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w10-runtime-llvmir/#d-icmp-i1) · [W12 §2 推导](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w12-translation/#2-icmp-br) |
| 32 | 比较规范化 | 统一操作数对调后等价的有符号比较，让现有 CSE 识别它们。 | 2 | 2 | 优化器 · [W12 §2.1](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w12-translation/#21-icmp) · C6 p.40 推导 |

## B · 热点试验保留（8 项）

保留 #21、#35–37、#39–42。#41 让上轮 46 项中的 3 项受益。#21 和 #39 主要改善特定热点。#36 只传播布尔事实。

| 编号 | 方法 | 作用 | 理解 | 实现 | 来源 |
|---:|---|---|:---:|:---:|---|
| 21 | 直接尾递归消除 | 将整数参数的直接自尾调用改为回边，避免重复建立栈帧。 | 4 | 4 | 尾调用 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · 上轮 · C5 p.8、17–18 推导 |
| 35 | 提取公共因子 | 对块内仅使用一次的两个乘积提取公共因子，省去一次乘法。 | 2 | 3 | 因子 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · 上轮 · C6 p.45 推导 |
| 36 | 路径条件传播 | 把确定的布尔值传到只有一条入边的块，消除重复判断。 | 3 | 4 | 条件 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · 上轮 · [W12 §3、6.2 推导](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w12-translation/#3-if-llvm-ir) |
| 37 | 按字段或常量下标区分地址 | 写入字段或常量下标时，保留同一基址下已知不重叠的位置的值。 | 3 | 4 | 写入分析 · [W11 §2.1–2.4、3 推导](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w11-translation/#21) |
| 39 | 只读全局量常量传播 | 全模块排除写入和数组传参后，将只读全局对象的整数读取替换为零。 | 3 | 4 | 只读分析 · [W10 附录 E](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w10-runtime-llvmir/#e-global) · [W11 §3 推导](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w11-translation/#3) |
| 40 | 按前驱简化跳转 | 若常量入边可确定汇合处比较的结果，让该路径直达对应分支。 | 4 | 5 | 条件 · [W12 §3、6.2](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w12-translation/#3-if-llvm-ir) · C6 p.65 推导 |
| 41 | 跨迭代数组值复用 | 单写入循环中，将本轮 a[i] 的写入值传给下一轮对 a[i-1] 的读取。 | 4 | 5 | 迭代复用 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · 上轮 · C5 p.26 · [W12 §6.3 推导](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w12-translation/#63-phi) |
| 42 | 扩大内联范围 | 在循环中内联含一次分支、两个返回块的短函数，限制复制次数和大小。 | 3 | 5 | 生成 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · C5 p.14–18 推导 |

## C · 循环与 GVN（6 项）

保留 #43–48。#43 仅外提不变数组地址，#44 复用汇合处的等价标量。#45–48 限依赖可判定的规则遍历，#48 收益较小。

| 编号 | 方法 | 作用 | 理解 | 实现 | 来源 |
|---:|---|---|:---:|:---:|---|
| 43 | 多基本块循环外提 | 在带分支或嵌套的循环中提前算出不变的数组地址，保留条件访存。 | 4 | 5 | 循环外提 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · 上轮 · C6 p.32–33 推导 |
| 44 | 全局值编号 GVN | 为等价标量表达式编号，借助汇合处的 φ 复用不同路径上相同的计算。 | 4 | 5 | 值编号 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · C6 p.35–43 推导 |
| 45 | 循环交换 | 跨行访问占多数时，交换独立矩形遍历的内外层，让内层访问相邻元素。 | 4 | 5 | 矩形循环 · 上轮 · C5 p.26 推导 |
| 46 | 循环分块 | 按 32 列拆分大矩阵的混合方向访问，缩短重复访问同一缓存行的间隔。 | 4 | 5 | 矩形循环 · 上轮 · C5 p.25–26 推导 |
| 47 | 循环融合 | 合并相邻、同界且下标对齐的一维遍历，减少循环控制和重复读取。 | 3 | 5 | 一维循环 · 上轮 · C5 p.26 推导 |
| 48 | 循环分离 | 将长循环内互不依赖的多数组写入分成两次遍历，减少同时访问的数组。 | 3 | 5 | 一维循环 · 上轮 · C5 p.26、C6 p.59–61 推导 |

## 归纳变量消除（1 项）

保留 #49 的同值合并和退出条件改写。按偏移或倍数重算在初筛中回退，已移除。#51–53 继续关闭。

| 编号 | 方法 | 作用 | 理解 | 实现 | 来源 |
|---:|---|---|:---:|:---:|---|
| 49 | 冗余归纳变量消除 | 展开后合并同步计数器，或在终值不会提前出现时用另一计数器判断退出。 | 4 | 5 | 归纳变量 · 上轮 · C6 p.30、32–33 推导 |

## 长期研究（3 项）

这些方向需要更完整的依赖分析或较大的结构调整。先确认能覆盖热点，再选择一项深入。

| 编号 | 方法 | 作用 | 理解 | 实现 | 来源 |
|---:|---|---|:---:|:---:|---|
| 22 | 通用别名分析 | 跨参数、动态索引和调用判断地址重叠，为内存优化提供依据。 | 5 | 5 | [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · [W11 §2–4 推导](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w11-translation/#2) |
| 24 | 自动向量化 SIMD | 对可证明相互独立的迭代批量运算，提高数据吞吐量。 | 5 | 5 | [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) |
| 25 | 跨过程优化 IPO | 跨函数传播参数常量和读写信息，减少保守的重复计算与访存。 | 5 | 5 | [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · [W10 §5.3 推导](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w10-runtime-llvmir/#53-call-ret) |

## D · 暂缓复试（11 项）

以下均未启用。A 组移除 #33。B 组中 #23 和 #38 有明显回退，#34 相对仅展开的收益不稳定。其他方向沿用历史取舍。

| 编号 | 方法 | 作用 | 理解 | 实现 | 来源 |
|---:|---|---|:---:|:---:|---|
| 19 | 归纳变量强度削弱 | 用固定步长递增替代每轮的线性乘法，需权衡额外循环状态。 | 3 | 4 | [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998)（实验舍弃） · 上轮 |
| 23 | 聚合对象标量替换 SROA | 拆开不逃逸的局部结构体或固定下标数组，让字段也能提升为 SSA。 | 4 | 4 | B 组未保留 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · 上轮 · [W11 §1–2 推导](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w11-translation/#1) |
| 33 | 短路结果直接汇合 | 用布尔 φ 合并短路路径和右侧结果，只在需要整数时扩展。 | 3 | 3 | A 组未保留 · [W12 §7.3](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w12-translation/#73) · [W10 附录 D](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w10-runtime-llvmir/#d-icmp-i1) |
| 34 | 累加器拆分 | 将无相互依赖的整数归约拆成多条累加链，减少串行等待。 | 3 | 4 | B 组未保留 · [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · [W12 §6.3 推导](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w12-translation/#63-phi) |
| 38 | 合并连续地址计算 GEP | 将无中间解引用的字段和下标路径合并，保留可复用的行基址。 | 3 | 3 | B 组未保留 · [W11 §2.2、4](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w11-translation/#22-gep) |
| 50 | 多维数组行地址强度削弱 | 改写行偏移的乘法或递推方式，降低重复寻址成本。 | 4 | 4 | [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · 历史 5894294 撤回 |
| 51 | 单块 LICM 算术扩展 | 把不依赖迭代的普通加减乘移至循环外。 | 3 | 3 | [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · 历史 a07bc8a 回退 |
| 52 | 非负计数器取余简化 | 已证明非负时，省去对 2 的幂取余时的负数修正。 | 3 | 4 | [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · 历史 a07bc8a 回退 |
| 53 | 简单分支转 select | 把可安全计算的简单条件赋值改为值选择，减少跳转。 | 3 | 4 | [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998) · 历史 a07bc8a 回退 |
| 54 | 跨基本块内存值复用 | 沿确定没有干扰写入的路径复用读取，可能增加跨块栈读写。 | 4 | 4 | [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998)（实验舍弃） · 上轮 |
| 55 | 降低寄存器压力的指令调度 | 调整独立运算顺序，缩短临时值存活时间，避免不必要的溢出。 | 4 | 5 | 上轮（实测倒退） · C6 p.59–61 推导 |

## 验收与来源

先过回归、算术压力和随机差分，再在 Clang 19 -O0 下固定核心、交替运行，对比完整程序平均 CPU 时间。覆盖零次循环、余数迭代、短路副作用、别名、原地更新和递归。只保留多轮有稳定收益且没有明显综合回退的方案。

- [Week 10](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w10-runtime-llvmir/)　SSA、变量表示与整数语义
- [Week 11](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w11-translation/)　数组、结构体与 GEP
- [Week 12](https://sqlab-sustech.github.io/CS323-Compilers-2026F-docs/labs/w12-translation/)　控制流、φ 和短路求值
- [分享](https://chatgpt.com/s/cx_6b24f26440a08191b02c5b6d7f2ac998)　25 项原计划、后续实验、OJ 对比与回退记录
- C5　lecture.zip 中的 CS323_Chapter5.pdf，按 PDF 页码查阅
- C6　lecture.zip 中的 CS323_Chapter6_Code_Gen.pdf，按 PDF 页码查阅
- 上轮　第 5、6 章阅读计划及前两轮本地实验。部分为临时 IR 或等价程序对照。
- 历史　project6 分支的 5894294、c9ff723 和 a07bc8a 提交。
- 仓库实现　[算术](src/main/java/impl/Arithmetic.java)、[生成](src/main/java/impl/FunctionGenerator.java)、[控制流](src/main/java/impl/ControlFlow.java)、[提升](src/main/java/impl/Mem2Reg.java)、[传播](src/main/java/impl/ConstantPropagation.java)、[优化器](src/main/java/impl/Optimizer.java)、[运行库](runtime/runtime.c)、[循环展开](src/main/java/impl/LoopUnroll.java)、[写入分析](src/main/java/impl/Stores.java)、[局部化简](src/main/java/impl/LocalRules.java)、[尾调用](src/main/java/impl/TailCalls.java)、[因子](src/main/java/impl/Factors.java)、[条件](src/main/java/impl/Conditions.java)、[只读分析](src/main/java/impl/ReadOnly.java)、[迭代复用](src/main/java/impl/Carry.java)、[循环外提](src/main/java/impl/LoopMotion.java)、[值编号](src/main/java/impl/GlobalValues.java)、[矩形循环](src/main/java/impl/Rectangles.java)、[一维循环](src/main/java/impl/ParallelLoops.java)、[计数循环](src/main/java/impl/Counted.java)、[归纳变量](src/main/java/impl/Induction.java)。测试见[团队测试说明](tests/project6/README.md)。
