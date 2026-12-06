# 分片上传自动完成

1. `POST /v1/uploads` 的 JSON 中设置 `auto_complete: true`。省略时默认关闭；原有客户端仍需调用 `/complete`。创建时的 `bytes` 可省略。
2. 向 `POST /v1/uploads/{upload_id}/parts` 提交 multipart 表单。每个分片提交 `part_number` 和 `data`；客户端第一次知道总量时，可以在当前分片请求中附带 `total_parts` 和 `total_bytes`。两个字段必须同时提供，`total_parts` 在 1–10000 之间，`total_bytes` 必须为正、在系统上限以内，并与创建时声明的 `bytes` 一致（如已声明）。手动完成会话也可以提交这些字段，服务端会记录约束但不会自动合并。
3. 分片请求成功时返回 `upload.part`，并通过 `upload_status` 返回上传会话状态。启用自动完成的会话在返回 `completed` 时，分片响应还包含 `upload` 字段，其结构与 `/complete` 的响应一致，包含最终文件 `file`。服务端记录已写入的分片次数，分片编号无需按顺序提交；每次分片成功后都会判断是否可以合并，次数未达到 `total_parts` 时直接返回 `pending`，不读取存储侧清单。达到片数后，两个入口执行相同校验，要求片数恰好为 `total_parts`、编号连续、非末片至少 5 MiB、总字节数与 `total_bytes` 一致。
4. `GET /v1/uploads/{upload_id}` 返回 `Upload`。只有 `completed` 返回 `file`；`pending`、`completing`、`cancelled`、`expired` 不返回该字段。`expired` 是对过期 `pending` 的查询结果，不是新的数据库状态。

分片、查询、完成、取消和分片列表操作按全局唯一的 `upload_id` 定位。请求通过接口鉴权后，切换空间或更换 AK 均可继续操作。最终文件归属创建会话时记录的空间。

`pending` 时可重传同一编号覆盖原分片；`total_parts` 和 `total_bytes` 以首次提交的值为准，之后分片再携带不同值会被忽略，不返回错误。分片可以并发上传，同一编号重试沿用对象存储的覆盖语义。完成操作等待在途分片写入结束，再读取分片清单。进入完成阶段后不再接受分片上传。

如果自动合并失败，分片成功回执仍然有效。`pending` 可补传或覆盖分片，也可调用 `/complete`。已记录的 `total_parts` 和 `total_bytes` 对自动和手动完成都有效，不能通过 `/complete` 绕过；声明有误时须取消并重新创建会话。未记录总量元数据时，`/complete` 沿用原有规则。`completing` 可调用 `/complete` 继续完成，即使会话已经超过有效期；已合并的对象须通过大小校验才能完成恢复。对已完成的会话再次调用 `/complete` 返回同一文件。

两个完成入口返回相同的错误码和 HTTP 状态码。若分片已写入但自动完成失败，错误 body 还包含 `part` 和可查询到的 `upload_status`，客户端可以保存分片回执并重试 `/complete`。

会话被其他请求占用超过 10 秒时，分片和完成请求都会返回 409 `upload_busy`。该错误是暂时性的，重试同一分片（幂等）或直接调用 `/complete` 即可，与 `upload_state_conflict` 表示的状态冲突不同。

部署时先执行 `sql/26-update.20261202.sql`。分片上传继续使用现有 S3 存储实现；本地存储不支持分片上传。
