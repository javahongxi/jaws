# MySQL 索引失效：常见场景与排查

> 主题边界：只讲 **索引为什么会失效**——查询条件无法利用 B+ 树有序性的各类场景、隐式转换、优化器的成本判断，以及 EXPLAIN 排查要点。B+ 树本身的结构与回表定义见 [mysql-bplus-tree.md](./mysql-bplus-tree.md)，深分页场景下的索引优化见 [mysql-deep-pagination.md](./mysql-deep-pagination.md)，此处不重复。

---

先立结论：**MySQL 索引失效本质上是查询条件无法利用 B+ 树的有序性，或者优化器基于成本判断全表扫描更划算**。常见场景可以归为以下几类。

## 1. 违反联合索引最左前缀原则

联合索引 `(a, b, c)` 必须从最左列开始**连续匹配**。

```sql
-- 失效：跳过最左列 a
SELECT * FROM t WHERE b = 2 AND c = 3;
-- 部分生效：仅用到 a
SELECT * FROM t WHERE a = 1 AND c = 3;
-- 生效
SELECT * FROM t WHERE a = 1 AND b = 2;
```

## 2. 索引列参与函数或运算

索引存的是**原始值**，计算后的值无法匹配索引结构。

```sql
-- 失效
SELECT * FROM orders WHERE DATE(create_time) = '2025-03-17';
SELECT * FROM t WHERE id + 1 = 10;
-- 改法：把运算移到常量侧
SELECT * FROM orders
WHERE create_time >= '2025-03-17' AND create_time < '2025-03-18';
```

MySQL 8.0+ 可以用**生成列 + 索引**来绕开这个限制。

## 3. 隐式类型转换（高频踩坑）

字段类型和条件值类型不一致时，MySQL 会隐式转换导致失效。

```sql
-- 假设 mobile 是 VARCHAR
SELECT * FROM users WHERE mobile = 13888888888;   -- 失效
SELECT * FROM users WHERE mobile = '13888888888'; -- 生效
```

同理，JOIN 时两表字段**字符集/排序规则不一致**（如 `utf8mb4` 与 `latin1`）也会失效。

## 4. LIKE 以通配符开头

```sql
SELECT * FROM articles WHERE title LIKE '%MySQL';  -- 失效
SELECT * FROM articles WHERE title LIKE 'MySQL%';  -- 生效
```

B+ 树按**前缀**排序，`%` 开头无法定位起点，可改用全文索引。

## 5. 范围查询右侧列失效

联合索引中，一旦某列用了范围条件（`>`、`<`、`BETWEEN`、`LIKE`），其**右侧列**就用不上了。

```sql
-- 索引 idx(a, b)
SELECT * FROM t WHERE a > 10 AND b = 20;  -- 仅 a 生效，b 失效
```

优化思路：**把范围列放到联合索引的最后**。

## 6. OR 连接非索引列

```sql
-- 假设 age 有索引，name 无索引
SELECT * FROM users WHERE age = 18 OR name = '张三';  -- 退化为全表扫描
```

可改用 `UNION ALL` 拆分，或给所有 OR 列建索引触发 index_merge。

## 7. 负向查询

`!=`、`<>`、`NOT IN`、`NOT LIKE` 通常需要扫描大量不匹配记录，优化器大概率放弃索引。

```sql
SELECT * FROM users WHERE age != 18;
```

## 8. 其他容易被忽略的场景

- **结果集占比过大**：命中行超过全表 20%~30%，优化器认为全表扫描更快。
- **区分度过低**：性别、状态这类重复值多的字段，建了索引也可能被忽略。
- **IS NULL**：可能失效，`IS NOT NULL` 通常有效（视版本和统计信息而定）。
- **统计信息不准**：优化器成本估算错误，可用 `ANALYZE TABLE` 更新。

## 9. 排查工具

`EXPLAIN` 重点看：

| 字段        | 关注点                                             |
|-------------|----------------------------------------------------|
| `type`      | `ALL` 就是全表扫描                                 |
| `key`       | `NULL` 表示没用索引                                |
| `rows`      | 预估扫描行数                                       |
| `Extra`     | 是否 `Using filesort`（额外排序，可能拖慢查询）    |

## 小结

实际项目中，**隐式类型转换**和**联合索引顺序**是最常见的两个坑。建议写 SQL 时养成习惯：

- 字符串字段一定加引号；
- 联合索引按「**等值在前、范围在后**」的顺序设计。

### 验收问题（读完必须能答）

- [ ] 为什么跳过最左列会导致联合索引失效？`a = 1 AND c = 3` 能用上哪部分索引？
- [ ] 索引列上套函数为什么失效？MySQL 8.0+ 有什么绕开手段？
- [ ] VARCHAR 字段不加引号比较为什么会失效？JOIN 字符集不一致会怎样？
- [ ] 范围条件之后的联合索引列为什么用不上？设计索引时如何规避？
- [ ] 哪些情况下即便有索引，优化器也会主动选择全表扫描？
