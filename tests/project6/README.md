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
| `python3 tests/project6/run.py regression` | P6 公开样例、35 组 P5 输入和 55 个专项程序的 62 组输入 |
| `python3 tests/project6/run.py stress` | 191,486 组除法与余数对照、350 个随机函数各 20 组输入 |
| `python3 tests/project6/run.py bench` | 24 项性能对照，包含原有 6 项和 18 项内存访问测试 |

每份 SPL 经当前编译器生成 IR，使用 LLVM 验证后以 Clang `-O0` 链接官方 Runtime。测试失败时脚本以非零状态退出。输出不符时，在 `target/team-tests/` 查看对应的 SPL 和 IR，以及 `failed.stdin`、`expected.stdout` 和 `actual.stdout`。

- `special.json` 和 `project5.json` 每项包含 SPL 源码及一一对应的输入和期望输出。可以直接追加专项用例，空输入写成空字符串。
- `generators.py` 使用固定种子 323。算术预期值由 Python 按向零截断规则计算。随机测试的 `expected/0.txt` 到 `4.txt` 来自 P5 版本 785ad29，每行对应一组输入，按函数编号保存 70 个结果。修改生成器时需要用独立基线重新核对预期值。
- 性能测试固定在一个可用 CPU 核上，先预热，再交替顺序运行 10 轮。`C/current` 是等价 C 程序平均 CPU 时间除以当前程序平均 CPU 时间。结果仅供本地比较。如需对照历史版本，可通过环境变量 `P5_JAR`、`P0_JAR` 提供对应编译器的绝对路径。

测试源码和预期结果由 Git 管理。运行产物位于 `target/`，可用 `make clean` 清理。注意官方清理命令也会删除仓库根目录的 `submission.zip`。团队测试不会进入 `make handin` 生成的提交包。


## 与首次提交对照

新增的 18 项包含 5 种行宽的二维数组加法和乘法、4 种重复读取规模，以及写后读取、数组参数别名、函数修改全局数组和结构体字段访问。测试输入固定，所有版本的每次输出都必须与 C 参考程序一致。

如果本地 Git 历史包含 `a9e13d7`，可在仓库根目录运行以下命令。它会将首次提交的 ZIP 安装到独立目录构建，无须切换分支。请按实际位置设置 ANTLR JAR 的绝对路径。

```bash
export ANTLR_JAR="$PWD/libs/antlr-4.13.2-complete.jar"
first=$(mktemp -d)
git archive a9e13d7 | tar -x -C "$first"
bash "$first/oj-compile.sh" "$first/submission.zip" "$ANTLR_JAR"
FIRST_JAR="$first/project.jar" BENCH_ROUNDS=30 python3 tests/project6/run.py bench
```

脚本轮换各版本的运行次序，结果写入 `target/team-tests/benchmark.csv`。时间单位为毫秒。`first/current` 大于 1 表示当前版本更快。`same_IR` 为 True 时，两版生成的 LLVM IR 完全相同，耗时差异不应归因于本次优化。基线 JAR 和当前 JAR 必须使用不同路径，因为脚本会重新构建 `target/project.jar`。
