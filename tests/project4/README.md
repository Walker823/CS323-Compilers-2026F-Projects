# Project4 自测与提交

## 环境与运行

要求 Java 17、Python 3、zip/unzip，以及 `libs/antlr-4.13.2-complete.jar`。ANTLR JAR 为本地依赖，不随提交包上传。

在仓库根目录执行：

```sh
make test
bash scripts/test_project4.sh
make handin
```

自测脚本先构建并运行 10 个官方公开用例，再运行 102 个黑盒语义用例和 48 项 Java API 检查。可通过 `JAVA`、`JAVAC` 和 `ANTLR_JAR` 指定工具路径，例如：

```sh
JAVA=/path/to/jdk17/bin/java JAVAC=/path/to/jdk17/bin/javac bash scripts/test_project4.sh
```

`check.py` 中的输入及预期输出按 PDF 规则编写，检查标准输出全文、退出状态和标准错误；不会从当前实现自动生成预期答案。API 测试来自 Project3，已将原先仅供名称解析测试的数组返回表达式改为 Project4 合法的元素返回。

## 覆盖内容

- Project3 声明顺序、直接递归、前向引用、作用域遮蔽与恢复、重复声明、无效声明不登记。
- 基本表达式、全部一元与二元运算符、数组维度、结构体身份、组合成员和数组访问。
- 结构体整体赋值、括号与链式赋值、数组及子数组禁赋值、函数或赋值结果的成员禁赋值。
- 函数目标类别、实参数量、实参类型、完整数组类型比较，以及初始化、返回、条件检查。
- 全部 19 类诊断，原始 Token 与零起始行号，同行稳定顺序和跨行排序，依赖错误抑制与独立错误继续检查。
- 符号登记失败保留原对象和顺序；形参列表与作用域共享对象；结构体引用保持对象身份。

## 实现约定

`SemanticAnalyzer` 在源码顺序遍历中完成名称解析和类型检查。私有表达式结果包含类型与变量来源；空类型表示错误结果，阻止依赖它的后续类型检查。数组保留变量来源，访问到非数组元素后才可能成为合法赋值目标。函数调用、运算和赋值结果不保留变量来源。

类型相等按 `int`、数组每维长度及元素类型、结构体对象身份判断。所有错误交由现有 `ErrorReporter` 输出，公共 API、语法及框架保持不变。

## 提交与验证

当前机器未安装系统 `zip`；本次已从系统软件源下载并解包到忽略目录，可直接重新打包：

```sh
PATH="$PWD/target/handin-tools/usr/bin:$PATH" make handin
```

安装系统 `zip` 后可直接使用 `make handin`。`target/` 中的本地工具会被 `make clean` 删除。

`make handin` 生成 `target/project4-handin.zip`，仅包含：

- `src/main/java/impl/SemanticAnalyzer.java`
- `src/main/java/impl/type/StructType.java`
- `src/main/java/impl/symbol/FunctionSymbol.java`
- `src/main/java/impl/symbol/Scope.java`
- `src/main/java/impl/symbol/GlobalScope.java`

提交前应将 ZIP 覆盖到干净 Starter Code，再用 Java 17 构建并运行测试，确认未依赖其他本地源代码修改。自测文件不进入提交包。

官方隐藏测试未提供；本地自测通过不代表已经运行隐藏测试。仓库默认不含隐藏用例，因此不使用 `make test-all` 作为本地验收命令。

本次验收使用 Temurin 17.0.21：公开用例 10/10、语义用例 102/102、API 检查 48/48；将五文件 ZIP 覆盖到 `git archive HEAD` 导出的干净 Starter Code 后，重复以上检查通过。
