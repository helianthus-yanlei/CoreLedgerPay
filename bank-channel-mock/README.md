# bank-channel-mock

模拟外部渠道服务的独立 Spring Boot 应用，Spring MVC 技术栈。A00 只提供真实 Actuator 健康检查，尚未实现付款、查单、回执、账单或任何业务。

- 启动入口：`com.example.bank.channelmock.ChannelMockApplication`
- 应用名：`bank-channel-mock`
- 默认监听：`127.0.0.1:18084`，可用环境变量 `BANK_CHANNEL_MOCK_PORT` 覆盖端口
- 健康检查：`GET http://127.0.0.1:18084/actuator/health`，期望 HTTP 200 与 `{"status":"UP"}`
- 测试：在仓库根目录、JDK 17 下执行 `mvn.cmd -B -pl bank-channel-mock test`
- 运行：`java -jar bank-channel-mock\target\bank-channel-mock-0.1.0-SNAPSHOT.jar`
- 用途（后续任务）：模拟渠道订单、回执、对账文件与结算回执；不读取平台数据库生成渠道结果。
