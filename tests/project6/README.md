# Project 6 团队测试

在仓库根目录执行以下命令。脚本会先调用官方 Makefile 重新构建当前编译器。

```bash
python3 tests/project6/run.py
```

需要 Linux、JDK 17+、GNU Make、Python 3.10+、ANTLR4 complete JAR 和 LLVM 19（`opt-19`、`clang-19`）。Python 只用标准库。ANTLR JAR 没有放进 Git，脚本会依次查找 `libs/antlr-4.13.2-complete.jar` 和 `/usr/local/share/antlr/antlr.jar`。如果装在其他位置，指定自己的路径再运行。

```bash
export ANTLR_JAR=/absolute/path/to/antlr-4.13.2-complete.jar
python3 tests/project6/run.py
```

## 分组运行

| 命令 | 内容 |
|---|---|
| `python3 tests/project6/run.py regression` | 273 组输入，包括 P6 公开样例、35 组 P5 输入和 148 个专项程序的 237 组输入，另检查内联、LICM、展开、写入、表达式、热点、GVN、循环变换和归纳变量的 IR |
| `python3 tests/project6/run.py stress` | 191,486 组除法与余数对照、350 个随机函数各 20 组输入 |
| `python3 tests/project6/run.py bench` | 35 项性能对照，包含原有 6 项综合测试、18 项内存访问测试和 11 项 P2 测试 |

每份 SPL 经当前编译器生成 IR，使用 LLVM 验证后以 Clang `-O0` 链接官方 Runtime。测试失败时脚本以非零状态退出。输出不符时，在 `target/team-tests/` 查看对应的 SPL 和 IR，以及 `failed.stdin`、`expected.stdout` 和 `actual.stdout`。

- `special.json` 和 `project5.json` 每项包含 SPL 源码及一一对应的输入和期望输出。可以直接追加专项用例，空输入写成空字符串。
- `generators.py` 使用固定种子 323。算术预期值由 Python 按向零截断规则计算。随机测试的 `expected/0.txt` 到 `4.txt` 来自 P5 版本 785ad29，每行对应一组输入，按函数编号保存 70 个结果。修改生成器时需要用独立基线重新核对预期值。
- 性能测试固定在一个可用 CPU 核上，先预热，再交替顺序运行 10 轮。`C/current` 是等价 C 程序平均 CPU 时间除以当前程序平均 CPU 时间。结果仅供本地比较。如需对照历史版本，可通过环境变量 `P5_JAR`、`P0_JAR` 提供对应编译器的绝对路径。

测试源码和预期结果由 Git 管理。运行产物位于 `target/`，可用 `make clean` 清理。注意官方清理命令也会删除仓库根目录的 `submission.zip`。团队测试不会进入 `make handin` 生成的提交包。


## P2 专项测试

运行 `regression` 时，脚本会执行 [special.json](special.json) 中的 9 个内联和 LICM 专项程序、15 组输入，并检查优化后的 IR。即使程序输出正确，也能发现优化意外停用。可在 `target/team-tests/special-<用例名>.ll` 中查看结果。

| 用例 | 检查重点 |
|---|---|
| `inline-order`、`inline-alias` | 参数按顺序求值，写入和数组别名的效果保留 |
| `inline-nested`、`inline-limit` | 嵌套调用能展开。用变量相加构造 8 条和 9 条指令，避免常量重结合改变内联边界 |
| `inline-multiply` | `scale(x)` 内联后保留乘以 8 的 `mul`，乘以 `-1` 的两种操作数顺序均改为取负，覆盖最小有符号整数 |
| `licm-skip-div`、`licm-divrem` | 变量除数的运算留在循环内，零次循环可以安全跳过除零。安全的常数除法和取余在循环前计算 |
| `licm-memory`、`licm-row`、`licm-row-dynamic` | 地址不变时仍逐轮读取内存。固定三列完全展开，用动态起点检查行地址外提和列地址留在循环内 |

新增性能用例包括 [短函数调用](benchmarks/inline.spl)、[常数除法与取余](benchmarks/licm_divrem.spl)、[单数组行地址](benchmarks/licm_row.spl)，以及 2、4、8、16、32、64、128、256 列的二维数组加法。原有 18 项内存测试覆盖 5 种其他行宽的加法和乘法、4 种重复读取规模、写后读取、数组别名、函数修改全局数组和结构体字段访问。

## 与合入 P2 前或首次提交的版本对照

以下命令在独立目录中构建合入 P2 前的编译器，无须切换分支。若要与首次提交比较，把 `baseline` 改为 `a9e13d7`。本地需有相应的 Git 历史，请按实际位置设置 ANTLR JAR 的绝对路径。

```bash
export ANTLR_JAR="$PWD/libs/antlr-4.13.2-complete.jar"
first=$(mktemp -d)
baseline=5894294
git archive "$baseline" | tar -x -C "$first"
bash "$first/oj-compile.sh" "$first/submission.zip" "$ANTLR_JAR"
FIRST_JAR="$first/project.jar" BENCH_ROUNDS=30 python3 tests/project6/run.py bench
```

脚本轮换各版本的运行次序，每次输出都必须与 C 参考程序一致。结果写入 `target/team-tests/benchmark.csv`，时间单位为毫秒。`first/current` 是所选基线与当前版本的平均 CPU 时间之比，大于 1 表示当前版本更快。`same_IR` 为 True 时，两版生成的 LLVM IR 完全相同，耗时差异不应归因于本次优化。基线 JAR 和当前 JAR 必须使用不同路径，因为脚本会重新构建 `target/project.jar`。

## 优先试验新增回归

A 组增加 16 个程序、41 组输入，包括上面的动态起点测试。原有固定三列程序仍检查输出，并要求展开后没有分支。

| 用例 | 检查重点 |
|---|---|
| `unroll-*` | 变量交换、末轮值、负起点、零次循环、四路分组及尾部、接近 i32 上界、原地递推和变化的上界 |
| `write-*` | 自写回和覆盖写入、调用与别名、跨函数读取、子数组逃逸、删写入时保留输入副作用 |
| `const-chain`、`compare-canonical` | i32 回绕、常量合并、布尔往返以及严格和非严格比较 |
| `logical-value` | 短路右侧的输入次数和求值顺序 |

## 热点试验新增回归

B 组增加 25 个程序、47 组输入。覆盖尾递归的交换参数、多个返回点与局部地址，乘法回绕，路径事实作用域，字段别名，跨函数全局写入和子数组传参，跨迭代读写，分支内联的求值顺序和内存副作用。未保留方案的相关语义用例继续参加回归。

## 循环与 GVN 新增回归

C 组增加 27 个程序、39 组输入。除核对输出外，还检查每种优化是否确实触发，以及典型反例能否保持原有执行顺序。

| 用例 | 核对重点 |
|---|---|
| `motion-*`、`gvn-*` | 零次循环、条件除法、变化的下标、不同分支的值号、跨写入读取 |
| `swap-*`、`tile-*` | 非方阵、累加值与末轮计数、同一数组交叉读写、参数别名、完整分块与非整块宽度 |
| `fuse-*`、`split-*` | 相同与不同上界、偏移依赖、输入输出顺序、长数组独立写入和共享依赖 |

## 冗余归纳变量新增回归

#49 新增 16 个 `iv-*` 程序、33 组输入。检查同步计数、零次迭代、循环后的计数值、变化的上界、负步长、回绕和副作用。IR 检查要求正确合并同值计数器，保留四路展开，并拒绝可能提前结束或有额外用途的退出条件改写。

## 优化消融实验

[#49 消融报告](ablation/INDUCTION.md)和[逐程序数据](ablation/induction.csv)记录初筛与两轮复测。执行 `python3 tests/project6/ablation/ablation.py --induction --stress --rounds 30` 可关闭整项或分别关闭两种改写。原有 112 项、6 个探针和新增 19 项专项均参加。

[循环与 GVN 报告](ablation/LOOPS.md)及[逐项数据](ablation/loops.csv)记录 #43–48 初筛、收窄条件和两批复测。执行 `python3 tests/project6/ablation/ablation.py --loops --stress --rounds 24` 可逐项关闭这 6 项。原有 68 项、新增 44 项和 6 个探针分别统计。

[热点报告](ablation/HOTSPOT.md)及[逐项数据](ablation/hotspot.csv)包含 11 项初筛、重点复查和 8 项最终复测。执行 `python3 tests/project6/ablation/ablation.py --hotspot --stress` 可逐项关闭保留的 8 项，单列上轮 46 项、热点 22 项与探针 6 项。日常 `bench` 仍沿用原有 35 项。

[优先试验报告](ablation/PRIORITY.md)记录 9 项试验、8 项保留及最终组合复测。[逐用例结果](ablation/priority.csv)包含各批次 CPU 时间和加速比。执行 `python3 tests/project6/ablation/ablation.py --priority --stress` 可在当前源码上逐项关闭这 8 项。

[独立实验目录](ablation/README.md)包含消融报告、逐用例数据、实验脚本和历史版本复现命令。当前 #4 只保留乘以 `-1` 转取负。
