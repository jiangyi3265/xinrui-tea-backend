# 数据库文件与安全导入

- `ry_20250522.sql`：若依基础表、系统菜单、字典与初始化配置；含 DROP TABLE，只能用于全新空库。
- `tea_business.sql`：茶叶共享状态、审计、凭证唯一性及后台业务菜单/权限。
- `tea_seed.public.json`：新部署专用公开数据，包含两个明确标注的零库存示例商品、分类、初始化公告；会员、会话、订单、余额、出价和收款信息均不导入。

推荐通过 app 仓库的 [一键部署](https://github.com/jiangyi3265/xinrui-tea-app/blob/main/deploy/README.md) 执行。独立初始化类 `com.ruoyi.web.tea.DeploymentInitializer` 会验证新库、设置随机管理员密码并标记完成，重复执行不重置数据，非空/中断状态拒绝覆盖。

公开 JSON 不是当前真实业务数据库的备份。真实备份、用户资料和凭据只允许私密迁移，不得提交到这个 Public 仓库。已有数据库的升级不能直接重跑基础初始化 SQL。

## 交易数据分片与图片存储（2026-11-11）

`tea-business-blobs.sql` 增加 `tea_business_document` 和 `tea_business_blob`。交易根状态引用会员、商品和订单分片；图片按完整内容 SHA-256 去重，仅在私有数据库内存储，接口仍返回原来的图片内容。根状态行锁、全部分片更新、扣费、库存、审计和新增图片在同一事务中提交。

升级前备份完整数据库并停止业务服务，使用新版类 `com.ruoyi.web.tea.TeaStateStorageMigration compact` 执行可逆转换。类读取 `DB_URL`、`DB_USERNAME`、`DB_PASSWORD`，逐项核对恢复后的业务数据一致才提交。重试会重新组织分片，业务数值不变。不要删除被旧备份引用的存储记录。

备份必须包含上述两个表与 `tea_business_state`，不能仅导出根状态。回退旧版前，停止业务服务，使用新版迁移类的 `expand` 参数恢复完整根状态，再启动旧版代码；该过程保留期间新增的交易。直接查询根状态会看到存储引用，应通过服务层或迁移工具读取完整业务数据。Java 与私有引擎的协议 4 必须同步部署，缓存仅在数据库提交后发布，缓存丢失会重新读取数据库。
