# Project 6 编译优化与答辩指南

适用于 `project6-final` 的 v16 源码。本文按提交包中的实现讲解，行号对应提交 `d77cef6`。想了解 v16 相对 v15 的改动及当时的计时结果，可另读[版本报告](review/Final-v16.md)。

[1. 源码地图](#source) · [2. 算术与访存](#scalar) · [3. 控制流与函数](#calls) · [4. 循环与取余](#loops) · [5. 公式求值](#math) · [6. 向量与矩阵](#simd) · [7. SSA 与死代码](#ssa) · [8. 现场演示](#demo)

我们的编译器遍历 ANTLR 语法树，直接生成 LLVM IR。遇到表达式就尝试消除重复计算和多余访存，遇到循环则根据数据依赖选择公式求值、分组展开或向量计算。函数生成后，编译器根据控制流把部分局部变量转成 SSA，并清理死代码。判断一项优化能否使用，关键是能否保持原程序的求值顺序、可观察的读写和循环结束时的变量值。

**第一次读，先掌握三个例子。** 用 `inline.spl` 解释为什么可以消掉整个循环，用公开样例解释为什么要保留慢路径，用 `matrix.spl` 解释哪些迭代可以并行。随后按下表定位被追问的代码。第 8 节提供可直接运行的演示。

<a id="source"></a>

## 1. 从入口找到八个实现文件

[Main.java](src/main/java/Main.java#L12-L34) 调用解析器后，把 `Splc.ProgramContext` 传给 `IRGenerator.generate`。学生实现返回完整模块文本。框架的[验证与链接](src/main/java/Main.java#L151-L175)默认用 `opt-19 -passes=verify` 检查 IR，再由 `clang-19 -O0` 与运行库生成可执行文件。项目关注最终程序的 CPU 时间，Java 编译耗时和 IR 行数不能直接说明加速效果。

| 想回答的问题 | 源码入口 | 重点看什么 |
|---|---|---|
| 全局变量、函数及可内联函数如何登记？ | [IRGenerator.java](src/main/java/impl/IRGenerator.java#L19-L64) | 先登记当前函数以支持递归，生成完函数再登记内联候选 |
| 怎么知道数组一行有多宽、字段在哪里？ | [IrType.java](src/main/java/impl/IrType.java#L8-L55) | 数组逐层嵌套，结构体字段带位置和类型，决定后续寻址方式 |
| 优化在何处触发？ | [FunctionGenerator.java](src/main/java/impl/FunctionGenerator.java#L77-L118) | 每个函数一个 Visitor。三个常用入口是 [while](src/main/java/impl/FunctionGenerator.java#L296)、[调用](src/main/java/impl/FunctionGenerator.java#L1229)、[二元表达式](src/main/java/impl/FunctionGenerator.java#L1342) |
| 常数除法为何没有 `sdiv`？ | [Arithmetic.java](src/main/java/impl/Arithmetic.java#L25-L108) | 常量折叠、代数化简、乘法与移位、符号修正 |
| 怎样认出计数循环？ | [CountedLoop.java](src/main/java/impl/CountedLoop.java#L15-L96) | 提取计数器、边界、步长、方向和分组宽度，并检查循环体 |
| 哪些矩阵循环能一次算八列？ | [ColumnReduction.java](src/main/java/impl/ColumnReduction.java#L43-L97) | 识别两层循环的下标关系、清零、乘加、输出及可见变量 |
| 怎样跨基本块复用局部变量？ | [LocalFlow.java](src/main/java/impl/LocalFlow.java#L93-L142) | 从读取位置反向找定义，用 `phi` 合并多个前驱的值 |
| 没有用到的结果怎么删？ | [LiveCode.java](src/main/java/impl/LiveCode.java#L17-L103) | 函数内反向追踪活跃指令，模块内判断只写数组 |

### 一次编译的顺序

`语法树 → 生成单个函数并做局部优化 → LiveCode.retain → LocalFlow.promote → 拼接模块 → LiveCode.removeWriteOnlyArrays`

在 [generate 的返回语句](src/main/java/impl/FunctionGenerator.java#L115-L117)中，内层 `retain` 先执行。SSA 提升成功后还会再清理一次。只写数组要等所有函数生成完才能判定，因为一个函数写的全局数组可能被另一个函数读取。

当前版本直接处理自己生成的、每行一条指令的 IR 文本。读代码时应区分**语法树上的模式识别、生成时的值缓存、生成后的文本分析**。这里没有旧分支中独立的 `Optimizer.run`、通用 SCCP、全局值编号或通用循环分块流程。

<a id="scalar"></a>

## 2. 标量计算与内存访问

### 2.1 先求值，再化简

[visitBinaryExpr](src/main/java/impl/FunctionGenerator.java#L1342-L1363) 先按顺序求出左右两个值。[integerBinary](src/main/java/impl/FunctionGenerator.java#L1397-L1432) 和 [Arithmetic.binary](src/main/java/impl/Arithmetic.java#L25-L72) 再对这些值做改写。

| 方法 | 例子 | 正确性依据与限制 |
|---|---|---|
| 常量折叠、代数恒等式 | `3*7 → 21`，`x+0 → x`，`x*8 → x << 3` | 使用 32 位整数运算。常数除零不在 Java 中求值。`read()*0` 的结果可化为零，调用仍要保留 |
| 常量重结合、抵消 | `(x+7)-2 → x+5`，`(x+y)-x → y` | `sums` 记录已生成的加法及其操作数，匹配的是相同 IR 值。两次 `read()` 会得到不同的临时值 |
| 局部公共子表达式消除 | 让 `x*y` 和 `y*x` 使用相同的操作数顺序 | [pure](src/main/java/impl/FunctionGenerator.java#L52-L54) 以纯指令文本为键复用结果。普通新基本块会[清空缓存](src/main/java/impl/FunctionGenerator.java#L1639-L1654)，只有显式标记的单前驱路径继承 |
| 常量指数快速幂 | `x^5` 由平方和乘法组成 | [power](src/main/java/impl/FunctionGenerator.java#L1385-L1395) 对 0～32 的常量指数展开，负指数返回 0，动态或更大的指数调用[运行库](runtime/runtime.c) |

### 2.2 常数除法和取余，负数是关键

**除以 2 的幂。** 以 `-7 / 4` 为例，算术右移两位会得到 −2，SPL 要向零截断得到 −1。[quotient](src/main/java/impl/Arithmetic.java#L76-L88) 对负数先加 `4−1`，再右移。正数偏置为零。求余时可把加过偏置的数清掉低位，再用原数减去这个倍数，所以 `-7 % 4 = -3`。

**除数的绝对值不是 2 的幂时。** [positiveQuotient](src/main/java/impl/Arithmetic.java#L90-L108) 对除数绝对值 `d` 取 `k = floor(log₂ d)`，预先算好 `M = ceil(2^(32+k) / d)`。运行时把被除数符号扩展到 i64，乘 M 后算术右移 `32+k` 位。代码会约掉乘数和分母共有的 2 的幂。

- 为什么取整可靠？设被除数为 x。向上取整使乘数增加不到 1，因此商的误差绝对值小于等于 `|x| / 2^(32+k)`，至多为 `1 / 2^(k+1)`，严格小于 `1/d`。非整数商距离相邻整数至少有 `1/d`。正数向下取整得到正确商，负数因使用偏大的倒数且算术右移向下取整，要再加 1，恰好整除时也一样。例如 `-14 / 7` 的乘法和右移给出 −3，加 1 后才是 −2。
- 除数为负时对商取负。求余可用 `x − (x / |d|) × |d|`。运行时除数未知就保留一般的 `sdiv` 或 `srem`。
- 如果已证明被除数非负，[boundedBinary](src/main/java/impl/FunctionGenerator.java#L1442-L1487) 能省掉符号修正。若还知道 `0 ≤ x < 2d`，则 `x % d` 只需比较一次，选择 `x` 或 `x-d`。

### 2.3 为什么同一个变量有时要重新加载？

[Address 与 Value](src/main/java/impl/IRGenerator.java#L161-L175) 分别代表存储位置和已经算出的值。[value / store](src/main/java/impl/FunctionGenerator.java#L1572-L1601) 按地址能否被其他途径访问，采用两种策略。

- **私有整数。** SPL 没有取局部整数地址的操作。`known` 缓存最新值，`dirty` 保存待写回值。连续写同一变量只需保留最后一个值。在[分支前](src/main/java/impl/FunctionGenerator.java#L1624-L1633)提交待写回值，离开作用域时[丢弃已失效的局部写入](src/main/java/impl/FunctionGenerator.java#L150-L160)。
- **数组、字段和全局内存。** `memory` 复用同址已知值，也能消除同值写回。不同指针可能指向同一位置，因此普通写入和[实际函数调用](src/main/java/impl/FunctionGenerator.java#L1548-L1552)会清除可能受影响的缓存。同一结构体的不同字段、同一组基址上的不同常量偏移可分别追踪。
- **地址计算。** [visitSubscriptExpr](src/main/java/impl/FunctionGenerator.java#L1190-L1209) 在展开组内先算 `&a[first]`，再以元素为单位做偏移。只接受已检查范围内的偏移，避免把可能发生 i32 回绕的下标相加直接改成指针相加。

**反例。** [inline-alias](tests/project6/special.json#L529) 先读 `x=a[0]`，再写 `b[0]=7`，最后返回 `x+a[0]`。初始 `a[0]=4`。传入两个独立数组时返回 8，传入同一个数组时返回 11。仅凭参数名不同就复用第一次读取会算错。

<a id="calls"></a>

## 3. 控制流、内联与递归

| 变换 | 实现与适用条件 | 答辩时可举的例子 |
|---|---|---|
| 短路与条件化简 | [branchOn / condition](src/main/java/impl/FunctionGenerator.java#L1499-L1546) 在条件位置直接生成跳转，比较可直接产生 i1，遇到逻辑非就交换真、假两个目的块。在值位置由 [visitLogicalExpr](src/main/java/impl/FunctionGenerator.java#L1365-L1383) 用 `phi i32` 汇合 | [logical-value](tests/project6/special.json#L661) 中 `a` 为零时必须跳过 `a && read()` 的右侧 |
| 分支转 `select` | [selectAssignments](src/main/java/impl/FunctionGenerator.java#L233-L294) 检查每臂只有一次私有整数赋值，[speculative](src/main/java/impl/IRGenerator.java#L105-L113) 排除调用、数组读取、赋值、除余等。两臂写同一目标时，这条赋值优化只在展开组内使用 | `if (c) { s=s+x; } else { s=s-y; }` 可先选增量 `x` 或 `-y`，再加到 `s`。若一臂为 `read()`，提前计算会多消费输入 |
| 小函数内联 | [inlineable](src/main/java/impl/IRGenerator.java#L55-L101) 限制函数体至多 52 个 token，支持短直线函数、受限双返回分支或单循环加返回。[visitCallExpr](src/main/java/impl/FunctionGenerator.java#L1229-L1293) 先按序求完实参，用以全局为父作用域的新环境生成函数体 | [inline-order](tests/project6/special.json#L523) 的 `pair(read(),read())` 必须先取十位再取个位。数组传地址，整数按值捕获 |
| 剥离第一次迭代 | [循环内联路径](src/main/java/impl/FunctionGenerator.java#L1278-L1287) 在循环条件能安全提前计算且已知为真时，先执行一次循环体，随后仍生成剩余循环 | [gcd.spl](tests/project6/benchmarks/gcd.spl) 调用 `gcd(i,100003)`。第一次余数可用常数除余优化，后续除数会变，仍有 `srem` |
| 直接尾递归消除 | 对全整数参数、整数返回值的直接自尾调用，[建立入口](src/main/java/impl/FunctionGenerator.java#L94-L99)并在 [visitReturnStatement](src/main/java/impl/FunctionGenerator.java#L180-L207) 先求出全部新参数，再写回并跳转 | [tail-swap](tests/project6/special.json#L673) 的 `return f(n-1,b,a)` 要同时交换 a、b。顺序覆盖会丢失旧 a |
| 非尾递归有界展开 | [检查基本情形与展开预算](src/main/java/impl/FunctionGenerator.java#L99-L137)，[guardedCall](src/main/java/impl/FunctionGenerator.java#L1295-L1329) 在调用点先检查基本情形。短函数可额外展开一层，继续递归仍保留调用 | [recursion_dp.spl](tests/project6/benchmarks/recursion_dp.spl#L1) 的 `fib(n-1)+fib(n-2)` 返回后还要相加。此处减少部分递归调用，没有做记忆化，复杂度仍为指数级 |

<a id="loops"></a>

## 4. 一个 while 会走哪条路径？

先打开 [visitWhileStatement](src/main/java/impl/FunctionGenerator.java#L296-L353)。它按下面的顺序尝试，各步骤可能接着处理上一阶段剩余的迭代。

```text
while
 ├─ 匹配矩阵按列乘加？       → 先生成整组八列的代码，继续处理余列
 ├─ 匹配计数循环？           → emitGroups
 │   ├─ 能直接算出标量终值？ → 公式求和或复合变换，完成
 │   ├─ 能覆盖固定次数？     → 完全展开或固定分组，完成
 │   └─ 其余合格循环         → 运行时检查，执行完整组，再处理余项
 └─ 原始循环或余项           → 按原条件逐次检查，必要时旋转循环
```

**特别留意返回值。** [emitGroups](src/main/java/impl/FunctionGenerator.java#L431-L524) 返回 `true` 表示整个循环已处理完。`false` 既可能表示没匹配，也可能表示已生成 `group.body`，还需要调用者补上 `group.tail` 后面的标量循环。

### 4.1 识别与安全检查

[CountedLoop.match](src/main/java/impl/CountedLoop.java#L15-L96) 要求左侧是计数器，条件为 `<`、`<=`、`>` 或 `>=`，最后一条语句按方向更新计数器。边界可以由名字、常数和加减乘组成。循环体不能改写计数器、边界或步长，不能任意提前返回，调用和分支也受限。[emitGroups](src/main/java/impl/FunctionGenerator.java#L431-L459) 进一步检查计数器是私有整数、边界和步长稳定。只看语法形状还不够。

| 选择 | 代码怎样做 | 为什么这样做 |
|---|---|---|
| 循环不变量外提 | [prepareGroup](src/main/java/impl/FunctionGenerator.java#L718-L732) 先收集会变化的名字，再由 [liftArithmetic / stable](src/main/java/impl/FunctionGenerator.java#L789-L810) 提前生成可复用表达式 | 只接受稳定的私有整数与安全运算。除余要求正整数字面量除数，避免把零次循环内的潜在除零移到入口 |
| 完全展开或固定分组 | [fixedGroups](src/main/java/impl/FunctionGenerator.java#L814-L848) 根据起点、终点和方向计算次数。至多为初始组宽两倍时直接展开，更长且满足整除等要求时每组检查一次终点 | 零次直接跳过，若最终步可能回绕则拒绝这条固定路径 |
| 动态分组 | [组宽和入口检查](src/main/java/impl/FunctionGenerator.java#L470-L504) 用 i64 计算门槛。对 `i<n`、正步长 `s`、宽度 `W`，检查 `i < n-(W-1)×s` | 等价于最后一轮仍满足原条件。扩大位宽避免门槛自身溢出。运行时步长非正则不进快路径，组末用实际更新后的 i32 计数器重新判断 |
| 标量展开和加法归约 | [emitLanes](src/main/java/impl/FunctionGenerator.java#L850-L891) 依次生成多轮。若 [simpleReduction](src/main/java/impl/FunctionGenerator.java#L895-L927) 证明各项不读取累加器且没有调用，就用 `pairSum` 两两相加 | 普通展开保持先后依赖。可重排的加法按模 2³² 结合，平衡加法树能缩短串行依赖 |
| 循环旋转与带条件展开 | [普通循环路径](src/main/java/impl/FunctionGenerator.java#L303-L353) 保留首次检查，短条件移到循环体末尾再判断。部分短 `&&` 循环可复制四份，每份仍先检查条件 | 零次循环不执行循环体，短路右侧仍按需执行。较长条件保留共享判断块以限制代码体积 |

**组宽与向量宽度是两个概念。** 计数循环去掉最后一步后的语句合计至多 64 个 token 时初始宽度为 4，65～120 时为 2，超过 120 则放弃此匹配。之后可按用途改成 8、某个小周期，固定长度向量归约还可能用 16。单条整数向量运算的宽度仍为 4。

### 4.2 用公开样例手推范围分析和取余

[公开样例](examples/sample.spl) 从 `i=0, total=0` 开始，每轮执行以下三句。

```c
x = (x * 17 + i % 97) % 100003;
total = (total + x) % 100003;
i = i + 1;
```

这里不能把四次 `x` 更新同时算完，因为下一轮需要上一轮的结果。v16 仍能**按原顺序展开四轮，减少条件判断和重复取余**。

1. **入口检查。** [inferRecurrences / boundOf](src/main/java/impl/FunctionGenerator.java#L737-L787) 尝试证明每次更新后变量仍落在某个区间。`x` 来自输入，所以[运行时检查](src/main/java/impl/FunctionGenerator.java#L460-L469)会生成 `icmp ule i32 %x, 100002`。按无符号数比较，一次排除负数和大于 100002 的数。还必须有足够的剩余迭代。
2. **归纳证明。** 假设 `0 ≤ x ≤ 100002`，则 `x×17 + i%97 ≤ 100002×17 + 96 = 1700130`，没有有符号溢出。对 100003 取余后，新的 x 仍在原区间。`total` 从 0 开始，`total+x ≤ 200004 < 2×100003`，所以只需一次比较和条件减法。
3. **传递余数。** [collectModuli / shiftResidue](src/main/java/impl/FunctionGenerator.java#L691-L709) 记录组首的 `r=i%97`，组内只需计算 `r+偏移` 并在越界时减 97。若 `r=95`，四轮余数为 95、96、0、1，下一组从 2 开始。除数大于组宽，因此一次减法足够。
4. **处理余项。** `n=6, x=7` 时跑一组四轮和两轮标量，输出 `17953`。`n=6, x=-1` 时入口检查失败，六轮都走原有符号计算，输出 `-45222`。`n=0` 时输出 0。

还有一种小周期优化。[smallPeriod](src/main/java/impl/FunctionGenerator.java#L676-L687) 可为部分单更新循环选择 2～12 之间的周期作为组宽。若起点已知且非负、单位步长、除数整除组宽，各组相同位置的余数相同，[boundedBinary](src/main/java/impl/FunctionGenerator.java#L1450-L1459) 可以直接返回常数。公开样例的 97 大于组宽，走的是上面的余数传递路径。

<a id="math"></a>

## 5. 能否直接求出循环终值？

[summarizeScalar](src/main/java/impl/FunctionGenerator.java#L528-L569) 要求严格边界、字面量步长 1、一次私有整数更新和一次计数器更新。[degree](src/main/java/impl/FunctionGenerator.java#L571-L603) 递归检查表达式的次数和依赖。加减取最高次数，乘法将次数相加。依赖变化下标的除余、数组读取或有副作用的调用会阻止公式化。

先按有符号比较确定循环会不会执行。若不执行，保留起点和初值。否则严格边界和单位步长保证结束下标等于边界。跨度最多为 2³²−1，代码把次数视为无符号 i32，计算组合数时零扩展到 i64。

### 5.1 多项式累加，最多看前三项

对 `s = s + f(i)`，当每轮增量至多为二次多项式时，[sumDifferences](src/main/java/impl/FunctionGenerator.java#L613-L643) 按实际方向取前三个增量 `f₀, f₁, f₂`。一次差分为 `Δ=f₁−f₀`，二次差分为 `Δ²=f₂−2f₁+f₀`。二次多项式的二次差分恒定，第 j 项就是 `f₀ + jΔ + C(j,2)Δ²`。对 n 项求和得到

```text
s_end = s_start + n·f₀ + C(n,2)·Δ + C(n,3)·Δ²
```

**手算。** `i` 从 0 到 3，增量为 `i*i`，前三项为 0、1、4，故 `Δ=1`、`Δ²=2`。四项增量和为 `4×0 + 6×1 + 4×2 = 14`，与 `0+1+4+9` 相同。运行时工作量由 O(n) 降至 O(1)。

**为什么不能先乘再除？** `n(n−1)` 可用无符号 64 位容纳，逻辑右移一位得到 `P=C(n,2)`。再乘 `n−2` 可能超出 64 位。代码把 `P` 拆成 `3q+r`，转算 `q(n−2)+r·floor((n−2)/3)`。当 r 非零时，连续三个整数中能被 3 整除的一定是 `n−2`。这样先完成必要的除法，后续乘加只需保留最终 i32 的低位。n 为 0 或 1 时 P 和 r 都为零。

[inline.spl](tests/project6/benchmarks/inline.spl) 是一个增量与计数器无关的例子。`f(x)=3x+1` 是可内联的纯单返回函数，实参在循环内不变。`while(n>0)` 每次累加同一个值并让 n 减 1，最终写出 `max(n,0)×(3x+1)`。输入 `10000000 3` 时输出 `100000000`。检查 `main0` 会看到 `select` 和乘法，既无对 f 的调用，也无循环回边。模块中仍有 f 的定义。

### 5.2 仿射递推，用变换的平方跳过多轮

对 `x = a*x+b`，a、b 必须不随迭代改变，右端关于 x 至多一次。[probe](src/main/java/impl/FunctionGenerator.java#L607-L611) 临时把 x 绑定为 0 和 1，得到 `b=F(0)`、`a=F(1)−F(0)`。这些表达式可以含运行时输入，无需预知具体数值。

[applyRepeated](src/main/java/impl/FunctionGenerator.java#L647-L673) 从低位到高位读取次数。当前位为 1 就把当前变换应用到 x。随后把变换平方，即 `F(F(x))=a²x+(a+1)b`，再将次数逻辑右移一位。每次把所代表的轮数加倍，总共 O(log n) 步，32 位计数最多检查 32 位。斜率已知为 1 或 0 时还能直接算出结果。

**手算。** 从 `x=1` 开始执行四次 `x=2*x+3`，逐轮为 5、13、29、61。平方两次得到 `F²(x)=4x+9`、`F⁴(x)=16x+45`，代入 1 同样得到 61。若改为 `x=2*x+i`，偏置每轮变化，这条固定变换就不能直接套用。

<a id="simd"></a>

## 6. SIMD 向量化与矩阵乘法

**如何在 IR 中区分展开和向量化？** 展开可能只是连续出现四条 `add i32`，减少了分支。向量化会出现 `add <4 x i32>`，一条 IR 指令表达四路运算。这里是单线程内的数据并行，具体机器指令由后端选择，不能据此承诺四倍加速。

### 6.1 连续读写和点积

| 场景 | 判断和生成代码 | 安全条件或取舍 |
|---|---|---|
| 数组填充、复制、逐元素计算 | [canPack / packable](src/main/java/impl/FunctionGenerator.java#L932-L987) 检查资格，[packStores / packed](src/main/java/impl/FunctionGenerator.java#L989-L1035) 将标量广播，下标叠加 `[0,1,2,3]`，每次写入四个 i32 | 单位步长、宽度为 4 的倍数、单条数组赋值。偏移读取需要证明源和目标来自不同存储对象。`a[i]=a[i-1]+1` 必须看到前一轮新值，不能成批读取旧值 |
| 数组求和、点积 | [vectorAccumulator / carriedSum](src/main/java/impl/FunctionGenerator.java#L1039-L1066) 检查累加项，[vectorSum / carryVector](src/main/java/impl/FunctionGenerator.java#L1068-L1099) 做向量乘加 | 只写私有累加器，读取连续元素。多次读取的归约可用 `phi <4 x i32>` 跨组保留部分和。固定分组路径还要求至少 128 次才尝试跨组保留，减少短循环的额外开销 |
| 两字段结构体数组 | [vectorTerm / emitVector](src/main/java/impl/FunctionGenerator.java#L1112-L1171) 用 `shufflevector` 提取字段，`vectorLoads` 复用组内相同向量读取 | [fields.spl](tests/project6/benchmarks/fields.spl) 中两个字段均为 i32，连续读取四对，再分别选下标 0、2、4、6 和 1、3、5、7。其他结构布局没有套用这条规则 |

**点积为什么只需最后合并一次？** 在[点积用例](tests/project6/benchmarks/priority_cases.py#L26)中，从当前位置起将连续八个乘积记为 p₀ 到 p₇。处理八项后，四路可以分别保存 `[p₀+p₄, p₁+p₅, p₂+p₆, p₃+p₇]`，下一组继续累加。[horizontalSum](src/main/java/impl/FunctionGenerator.java#L1101-L1110) 先交换前后两对并相加，再交换相邻两项并相加，取第 0 路就是总和。原来的标量初值只加一次，余项沿用标量循环。这个推导依赖整数回绕加法的结合律。

**怎样区分 `phi` 与 `select`？** `phi` 根据控制流从哪条边进入当前块选择对应值。`select` 根据一个 i1 条件在两个已生成的值之间选择。前者可以让不同路径各自计算，后者不能阻止某个操作数的生成代码执行，因此要先排除会引入额外副作用的计算。

### 6.2 矩阵乘法，八个相邻列共用一个左操作数

看 [matrix.spl](tests/project6/benchmarks/matrix.spl#L5-L8) 的核心 `s=s+a[i][k]*b[k][j]`。原始内层循环固定 j、改变 k，每次读取 B 的下一行。v16 固定 i，每次取相邻八列，让 k 在这八列内推进。

```text
一次 k 迭代
A[i][k]       → 广播成 [a, a, a, a]
B[k][j…j+3]   → [b0,b1,b2,b3]  → 乘以广播值，加到第一组四列
B[k][j+4…j+7] → [b4,b5,b6,b7]  → 乘以广播值，加到第二组四列
```

1. [ColumnReduction.match](src/main/java/impl/ColumnReduction.java#L43-L97) 确认清零位置、内外计数器、乘积下标、累加方向和写回关系。支持写结果矩阵、可选的总和，以及直接累加到一个总和的形式。
2. [ownedMatrix / emitColumns](src/main/java/impl/FunctionGenerator.java#L355-L389) 进一步检查数组来自当前函数或全局分配、边界和行号稳定。匹配时已排除输出覆盖输入。例如若 C 就是 A，写入 `C[i][0]` 会改变下一列本应读取的 `A[i][0]`，八列一起算就会用错值。
3. [深度循环](src/main/java/impl/FunctionGenerator.java#L390-L409) 用两个向量 `phi` 保存八个部分和。一次加载 A 的一个元素，用 `insertelement` 和 `shufflevector` 广播，再连续加载 B 的两组四列。
4. [保存结果与余列](src/main/java/impl/FunctionGenerator.java#L410-L428) 按需写 C、更新总和、最后一列的归约值和外部可见的 k。深度非正时走零值路径。j 每次加 8，不足八列回原循环。示例输入 220 时每行有 27 个完整组和 4 个余列。

矩阵乘法仍是 O(n³)。收益来自 B 的连续访问、A 的复用和向量乘加。这里识别的是满足特定依赖关系的乘加循环，任意二维遍历都能交换的说法不成立。

<a id="ssa"></a>

## 7. 生成 IR 后如何处理变量和死代码？

### 7.1 按需构造静态单赋值形式（SSA）

看 [gcd.spl](tests/project6/benchmarks/gcd.spl) 的 `while(b!=0){int r=a%b; a=b; b=r;}`。以下摘取循环体里三条指令并重命名，方便手推。

```llvm
%a = phi i32 [ %arg0, %entry ], [ %b, %body ]
%b = phi i32 [ %arg1, %entry ], [ %r, %body ]
%r = srem i32 %a, %b
```

第一次进入时取实参。沿回边再进入时，新的 a 取上一轮的 b，新的 b 取上一轮的 r。两个 `phi` 同时依照进入当前块的边选择值，不会顺序覆盖。若最初 b 为零，入口判定直接到出口，返回原 a。

1. [promote](src/main/java/impl/LocalFlow.java#L93-L142) 从标签和跳转构造前驱关系，记录每个块内私有整数槽最后一次写入的值。读到本块尚未定义的槽，调用 [demand](src/main/java/impl/LocalFlow.java#L25-L33) 为“块入口、槽”先分配一个名字，再入队追溯。这样遇到循环回边时能复用已有名字。
2. [link](src/main/java/impl/LocalFlow.java#L46-L81) 从前驱查找出口值。忽略指回自身的值后，若剩下的值都一样，就直接替换。对仍未合并的值，调用 [writePhis](src/main/java/impl/LocalFlow.java#L83-L91) 生成合并指令。别名简化最多迭代 12 轮。
3. **为何有些函数仍有栈访问？** [入口限制](src/main/java/impl/LocalFlow.java#L93-L110) 会跳过带 `while.guard.`、`logic.rhs.` 或某些 `if.then.` 的函数，也限制文本长度和基本块数乘槽数。原因包括控制编译成本，以及 `-O0` 下某些汇合边上的复制可能增加寄存器溢出和栈读写。

### 7.2 死代码和只写数组

[LiveCode.retain](src/main/java/impl/LiveCode.java#L73-L103) 把调用、控制流和一般内存写入等放入工作队列，从这些必须保留的指令反查所用临时值的定义。没有被追踪到的计算可以删除。私有整数槽的写入也参与这种依赖追踪。

[removeWriteOnlyArrays](src/main/java/impl/LiveCode.java#L17-L71) 在整个模块内沿 `getelementptr` 追溯数组根对象。若出现读取、传给其他函数或无法归为普通标量写入的访问，就保守地保留。只对确认未暴露的数组删除 `store i32`，然后再清理无用的寻址和计算。

**反例。** [write-only](tests/project6/special.json#L619) 中 `a[3]=read()` 的写入可删，第二次 `read()` 必须执行。输入 `3 6 9`，程序输出 5、9。若连调用一起删掉，最后一次读取就会错误地得到 6。

<a id="demo"></a>

## 8. 现场演示和自测

在仓库根目录用 Bash 执行。只构建一次，再用 `--emit-ir` 单独输出 IR，避免把构建日志混进 `.ll` 文件。下列命令使用本机的 ANTLR 路径，其他环境可按[测试说明](tests/project6/README.md)设置。

```bash
export ANTLR_JAR="$PWD/libs/antlr-4.13.2-complete.jar"
make -s build
demo_dir=$(mktemp -d)
for src in examples/sample.spl tests/project6/benchmarks/{inline,matrix,fields,gcd,recursion_dp}.spl; do
    name=$(basename "$src" .spl)
    java -cp "target/project.jar:$ANTLR_JAR" Main --emit-ir "$src" > "$demo_dir/$name.ll"
    opt-19 -passes=verify -disable-output "$demo_dir/$name.ll"
    clang-19 -O0 -Wno-override-module "$demo_dir/$name.ll" runtime/runtime.c -o "$demo_dir/$name"
    echo "$name"
    "$demo_dir/$name" < "${src%.spl}.stdin"
done
echo "$demo_dir"
```

| 程序 | 随附输入对应的输出 | 打开 IR 后先找什么 |
|---|---|---|
| `inline` | `100000000` | `main0` 中的 `select` 和乘法。解释为什么没有循环回边 |
| `sample` | `52386` | `icmp ule`、`group.body`、`group.tail`、`while.body`。解释快慢路径如何汇合 |
| `matrix` | `127616979` | `depth.` 内的两个 `phi <4 x i32>`、广播和向量乘加 |
| `fields` | `144600000` | `shufflevector` 的偶数、奇数两组下标 |
| `gcd` | `1100009` | 被调函数中的 `phi`、调用者中第一次常数取余与后续 `srem` |
| `recursion_dp` | 依次输出 `2178309`、`52015` | `recur.call.` 及剩余的 `call i32 @spl.fib`，说明只有限展开 |

在同一个终端继续运行，分别验证完整组加余项、负初值回退和零次循环。

```bash
grep -E 'icmp ule|^group\.|^while\.' "$demo_dir/sample.ll"
printf '6 7\n'  | "$demo_dir/sample"
printf '6 -1\n' | "$demo_dir/sample"
printf '0 7\n'  | "$demo_dir/sample"
```

### 答辩前交叉提问

- **能证明什么？** LLVM 验证器检查 IR 结构与类型。程序行为要对照预期输出，还要手推空循环、别名、回绕和副作用。`python3 tests/project6/run.py regression` 覆盖 273 组输入，[stress](tests/project6/run.py#L84-L93) 另做除余和随机函数对照。
- **怎样判断优化真的发生？** 先找识别函数，再找实际生成的 IR。例如点积中出现向量加载说明做了向量读取，循环头的向量 `phi` 和出口处的水平求和才能说明跨组保存了部分和。仅凭输出正确无法确认哪条路径生效。
- **怎样说明性能？** [性能脚本](tests/project6/run.py#L114) 用参考程序平均 CPU 时间除以当前版本平均 CPU 时间。`python3 tests/project6/run.py bench --extended` 可运行 131 个性能程序和 6 个探针。区分 C 参考、历史版本与 OJ 三种比较口径。[v16 报告](review/Final-v16.md)里的 1.1102 倍来自相对 v15 的 58 个本地程序，不能直接作为 OJ 加速比。
- **为什么不对所有循环都用同一种优化？** 先问能否直接求终值，再问不同迭代能否交换读写，最后考虑代码体积、额外判断和寄存器压力。用二次累加、矩阵乘法和公开样例分别说明“消掉迭代”“并行计算独立列”“保留串行依赖”三种选择。
