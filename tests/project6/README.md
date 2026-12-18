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
| `python3 tests/project6/run.py regression` | 119 组输入，包括 P6 公开样例、35 组 P5 输入和 67 个专项程序的 83 组输入，另检查生成的 IR |
| `python3 tests/project6/run.py stress` | 191,486 组除法与余数对照、350 个随机函数各 20 组输入 |
| `python3 tests/project6/run.py bench` | 35 项性能对照，包含原有 6 项综合测试、18 项内存访问测试和 11 项 P2 测试 |

每份 SPL 经当前编译器生成 IR，使用 LLVM 验证后以 Clang `-O0` 链接官方 Runtime。测试失败时脚本以非零状态退出。输出不符时，在 `target/team-tests/` 查看对应的 SPL 和 IR，以及 `failed.stdin`、`expected.stdout` 和 `actual.stdout`。

- `special.json` 和 `project5.json` 每项包含 SPL 源码及一一对应的输入和期望输出。可以直接追加专项用例，空输入写成空字符串。
- `generators.py` 使用固定种子 323。算术预期值由 Python 按向零截断规则计算。随机测试的 `expected/0.txt` 到 `4.txt` 来自 P5 版本 785ad29，每行对应一组输入，按函数编号保存 70 个结果。修改生成器时需要用独立基线重新核对预期值。
- 性能测试固定在一个可用 CPU 核上，先预热，再交替顺序运行 10 轮。`C/current` 是等价 C 程序平均 CPU 时间除以当前程序平均 CPU 时间。结果仅供本地比较。如需对照历史版本，可通过环境变量 `P5_JAR`、`P0_JAR` 提供对应编译器的绝对路径。

测试源码和预期结果由 Git 管理。运行产物位于 `target/`，可用 `make clean` 清理。注意官方清理命令也会删除仓库根目录的 `submission.zip`。团队测试不会进入 `make handin` 生成的提交包。


## P2 专项测试

运行 `regression` 时，脚本会执行 [special.json](special.json) 中的专项程序，再检查其中 9 个程序的 IR。即使程序输出正确，也能发现优化意外停用。可在 `target/team-tests/special-<用例名>.ll` 中查看结果。

| 用例 | 检查重点 |
|---|---|
| `inline-order`、`inline-alias` | 参数按顺序求值，写入和数组别名的效果保留 |
| `inline-nested`、`inline-limit` | 嵌套调用能展开，8 条指令的函数内联，9 条的保留调用 |
| `licm-skip-div`、`licm-divrem` | 变量除数的运算留在循环内，零次循环可以安全跳过除零。安全的常数除法和取余在循环前计算 |
| `licm-memory`、`licm-row` | 地址不变时仍逐轮读取内存，行地址及不变的乘法外提后列地址仍在循环内计算 |
| `counter-rem`、`negative-counter-rem` | 非负计数器取余时使用掩码，负数起始时保留有符号余数语义 |
| `select-values`、`select-effects` | 两个结果按条件选择，分支内的 `read()` 只在条件成立时执行 |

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
