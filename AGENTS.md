## 编码规则

### 禁止防御性编程

### 一定要直白的清楚表达业务目的和逻辑

### 禁止使用var来声明java变量

### 禁止内部类，Builder 除外

- 目标类的 Builder 可以作为该类的静态内部类。
- 其他类型必须定义为独立文件中的顶层类型，不得使用成员内部类、局部类、匿名类或嵌套的 record、enum、interface；生产代码和测试代码均遵守此规则。

### 类型的 module 和 package 归属

- 新增或提取类型时，必须根据职责选择合适的 module，并放入对应使用域的 package。
- 除数据库 Entity 外，纯数据、无业务逻辑的类统一放在 `model` module 中，包括 DTO、请求/响应对象和无业务逻辑的 record；按使用域组织为 `com.dataagent.model.<使用域>`，例如 `account`、`export`、`git`、`workflow`。
- 对接数据库的 Entity 保留在原来的 `persistence` module 和 `com.dataagent.persistence.entity` package 中，不因纯数据类型规则调整位置。
- 包含业务逻辑或具体实现的类型放在承担该职责的 module 和对应业务 package 中。
