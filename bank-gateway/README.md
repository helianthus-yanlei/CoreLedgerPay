# bank-gateway

统一接入网关的独立 Spring Boot 应用，WebFlux 技术栈。A00 只提供真实 Actuator 健康检查，尚未接入路由、安全、限流或任何业务。

- 启动入口：`com.example.bank.gateway.GatewayApplication`
- 应用名：`bank-gateway`
- 默认监听：`127.0.0.1:18080`，可用环境变量 `BANK_GATEWAY_PORT` 覆盖端口
- 健康检查：`GET http://127.0.0.1:18080/actuator/health`，期望 HTTP 200 与 `{"status":"UP"}`
- 测试：在仓库根目录、JDK 17 下执行 `mvn.cmd -B -pl bank-gateway test`
- 运行：`java -jar bank-gateway\target\bank-gateway-0.1.0-SNAPSHOT.jar`
- 用途（后续任务）：客户端接入、路由、限流与临时防重键；不承担扣款或租户校验职责。
