# 分片上传自动完成

1. `POST /v1/uploads` 的 JSON 中设置 `auto_complete: true`。省略时默认关闭；原有客户端仍需调用 `/complete`。创建时的 `bytes` 可省略。
2. 向 `POST /v1/uploads/{upload_id}/parts` 提交 multipart 表单。普通分片提交 `part_number` 和 `data`；最后一片还需提交 `is_last=true`、`total_parts` 和 `total_bytes`。`total_parts` 等于该片编号（1–10000），`total_bytes` 必须为正、在系统上限以内，并与创建时声明的 `bytes` 一致（如已声明）。未开启自动完成的会话拒绝这些附加参数。
3. 每次分片请求仍返回 `upload.part`，并通过 `upload_status` 返回上传会话状态：`pending`、`completing` 或 `completed`。最后一片可以先到，后续分片也会触发检查。自动合并要求恰好 `total_parts` 片，编号连续，非末片至少 5 MiB，且总字节数与 `total_bytes` 相同。
4. `GET /v1/uploads/{upload_id}` 返回 `Upload`。只有 `completed` 返回 `file`；`pending`、`completing`、`cancelled`、`expired` 不返回该字段。`expired` 是对过期 `pending` 的查询结果，不是新的数据库状态。

`pending` 时可重传同一编号覆盖原分片；重试最后一片时，已提交的 `total_parts` 和 `total_bytes` 不能修改。不同编号的分片可以并发上传，同一编号重试沿用对象存储的覆盖语义。进入完成阶段后不再接受分片上传。

如果自动合并失败，分片成功回执仍然有效。`pending` 可补传或覆盖分片，也可调用 `/complete`。已记录的 `total_parts` 和 `total_bytes` 对自动和手动完成都有效，不能通过 `/complete` 绕过；声明有误时须取消并重新创建会话。未记录末片元数据时，`/complete` 沿用原有规则。`completing` 可调用 `/complete` 继续完成，即使会话已经超过有效期；已合并的对象须通过大小校验才能完成恢复。对已完成的会话再次调用 `/complete` 返回同一文件。

自动合并失败仍返回对应错误状态码，通常为 `409`。错误 body 除 `error` 外还包含已成功上传的 `part` 和当前 `upload_status`，客户端可以保存分片回执并重试 `/complete`。

部署时先执行 `sql/26-update.20261202.sql`。分片上传继续使用现有 S3 存储实现；本地存储不支持分片上传。
