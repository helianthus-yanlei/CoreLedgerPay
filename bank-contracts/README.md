# bank-contracts

跨服务边界协议的普通 Java jar（不是 Spring Boot 应用）。

- A00 只保留 `com.example.bank.contracts` 包声明占位，不定义任何协议类型、DTO 或业务代码。
- 不声明 `spring-boot-maven-plugin`，构建产物是普通 jar，不能通过 `java -jar` 启动。
- 不引入 Spring、Web 或中间件依赖。
