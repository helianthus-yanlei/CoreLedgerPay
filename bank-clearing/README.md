# bank-clearing

日终对账与清算服务的独立 Spring Boot 应用，Spring MVC 技术栈。A00 只提供真实 Actuator 健康检查，尚未实现日切、快照、对账、差错、结算或任何业务。

- 启动入口：`com.example.bank.clearing.ClearingApplication`
- 应用名：`bank-clearing`
- 默认监听：`127.0.0.1:18085`，可用环境变量 `BANK_CLEARING_PORT` 覆盖端口
- 健康检查：`GET http://127.0.0.1:18085/actuator/health`，期望 HTTP 200 与 `{"status":"UP"}`
- 测试：在仓库根目录、JDK 17 下执行 `mvn.cmd -B -pl bank-clearing test`
- 运行：`java -jar bank-clearing\target\bank-clearing-0.1.0-SNAPSHOT.jar`
- 用途（后续任务）：日切编排、三方对账、差错复核与结算清单；不直接改账、不自动给短款退款。
