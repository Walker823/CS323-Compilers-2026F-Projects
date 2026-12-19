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
| `python3 tests/project6/run.py regression` | 273 组输入，包括 P6 公开样例、35 组 P5 输入和 148 个专项程序的 237 组输入 |
| `python3 tests/project6/run.py stress` | 191,486 组除法与余数对照、350 个随机函数各 20 组输入 |
| `python3 tests/project6/run.py bench` | 35 项日常性能对照，覆盖算术、递归、函数调用和内存访问等场景 |
| `python3 tests/project6/run.py bench --extended` | 共 137 项，含日常 35 项、额外 96 项性能用例和 6 个专项探针 |

使用 `opt-19 -passes=verify` 验证生成的 LLVM IR，再以 Clang `-O0` 链接课程运行库。回归测试核对程序输出，不要求编译器使用特定的指令、标签名或循环结构。测试失败时脚本以非零状态退出。输出不符时，在 `target/team-tests/` 查看对应的 SPL 和 IR，以及 `failed.stdin`、`expected.stdout` 和 `actual.stdout`。

- `special.json` 和 `project5.json` 每项包含 SPL 源码及一一对应的输入和期望输出。可以直接追加专项用例，空输入写成空字符串。
- `generators.py` 使用固定种子 323。算术预期值由 Python 按向零截断规则计算。随机测试的 `expected/0.txt` 到 `4.txt` 来自 P5 版本 785ad29，每行对应一组输入，按函数编号保存 70 个结果。修改生成器时需要用独立基线重新核对预期值。
- 性能测试固定在一个可用 CPU 核上，先预热，再交替顺序运行 10 轮。`C/current` 是等价 C 程序平均 CPU 时间除以当前程序平均 CPU 时间。结果仅供本地比较。如需对照历史版本，可通过环境变量 `P5_JAR`、`P0_JAR` 提供对应编译器的绝对路径。

测试源码和预期结果由 Git 管理。运行产物位于 `target/`，可用 `make clean` 清理。注意官方清理命令也会删除仓库根目录的 `submission.zip`。团队测试不会进入 `make handin` 生成的提交包。

## 性能结果

测试脚本将每项的平均 CPU 时间（毫秒）写入 `target/team-tests/benchmark.csv`。可通过环境变量 `BENCH_ROUNDS` 调整正式计时轮数。若要与另一份编译器对比，将 `FIRST_JAR` 指向独立保存的 JAR 文件，避免被构建过程覆盖。

```bash
FIRST_JAR=/absolute/path/to/baseline.jar BENCH_ROUNDS=10 python3 tests/project6/run.py bench --extended
```

`first/current` 为基线耗时除以当前版本耗时，大于 1 表示当前版本更快。`same_IR` 表示两版的 LLVM IR 是否逐字节相同。汇总 131 项性能用例时，请单独统计名称以 `probe-` 开头的 6 个专项探针。
