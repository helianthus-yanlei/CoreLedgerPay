# bank-iam

身份与授权服务的独立 Spring Boot 应用，Spring MVC 技术栈。A00 只提供真实 Actuator 健康检查，尚未实现登录、角色、授权或任何持久化。

- 启动入口：`com.example.bank.iam.IamApplication`
- 应用名：`bank-iam`
- 默认监听：`127.0.0.1:18081`，可用环境变量 `BANK_IAM_PORT` 覆盖端口
- 健康检查：`GET http://127.0.0.1:18081/actuator/health`，期望 HTTP 200 与 `{"status":"UP"}`
- 测试：在仓库根目录、JDK 17 下执行 `mvn.cmd -B -pl bank-iam test`
- 运行：`java -jar bank-iam\target\bank-iam-0.1.0-SNAPSHOT.jar`
- 用途（后续任务）：登录主体、角色、授权与登录审计；不持有余额、不执行资金校验。
