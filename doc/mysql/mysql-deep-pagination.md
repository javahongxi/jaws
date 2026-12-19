# MySQL 深分页为什么慢：无效扫描、回表与三种优化

> 主题边界：只拆解 `LIMIT offset, size` 在 **MySQL Server 层与 InnoDB 存储引擎交互**时的性能塌陷点——无效扫描、回表与随机 I/O 放大，并给出生产环境的三种优化与配套避坑。以 InnoDB + 二级索引场景为准；执行计划细节、Buffer Pool 与 B+ 树本身的机制见 [mysql-bplus-tree.md](./mysql-bplus-tree.md)，不在本篇展开。

---

深分页慢的根因**不是数据量绝对值有多大**，而是 `LIMIT offset, size` 这种语法在底层执行时产生了巨大的**无效扫描 + 回表开销**。

## 1. 底层执行机制：慢在哪一步

以一条常见的后台分页 SQL 为例：

```sql
SELECT id, order_no, amount FROM t_order WHERE status = 1 ORDER BY created_at DESC LIMIT 1000000, 20;
```

从 Server 层与 InnoDB 的交互看，实际执行是这样的：

1. **顺序扫描与丢弃**：MySQL 没有"直接跳到第 100 万行"的能力，必须从满足条件的第一行开始逐行扫描计数。为拿到最终 20 条，它实际扫描了 1,000,020 行，并在 Server 层把前 100 万行**直接丢弃**。
2. **昂贵的回表（核心痛点）**：若 `status` 和 `created_at` 上建了二级索引，扫描这 100 万行时，由于查询需要 `order_no`、`amount` 字段，InnoDB 必须拿着二级索引里的主键 ID **逐条回聚簇索引回表**。
3. **随机 I/O 放大**：按 `created_at` 排序得到的主键 ID 在物理磁盘上高度离散，这 100 万次回表产生大量随机 I/O；即便有 Buffer Pool 缓存，上百万次 B+ 树查找与函数调用也会瞬间耗尽 CPU。

**结论**：明明加了索引、EXPLAIN 也显示走了索引，翻到后面依然卡死——慢的不是"有没有走索引"，而是"白干了 100 万次扫描和回表"。

## 2. 生产环境的三种核心优化

针对不同交互场景，通常有三条解法。

### 2.1 延迟关联（Deferred Join）—— 必须保留"跳页"的后台系统

核心思路：把"排序 + 跳过"的庞大工作量压缩到**只碰索引的子查询**里，将回表次数严格控制在 `size` 次。

```sql
SELECT o.id, o.order_no, o.amount
FROM t_order o
INNER JOIN (
    -- 子查询只查主键，走覆盖索引，避免这 100 万行的回表
    SELECT id FROM t_order
    WHERE status = 1
    ORDER BY created_at DESC
    LIMIT 1000000, 20
) t ON o.id = t.id;
```

效果：扫描行数仍是 100 万，但子查询是**覆盖索引扫描（不回表）**，性能有数量级提升。

### 2.2 游标分页（Cursor / Keyset Pagination）—— C 端信息流、无限滚动

核心思路：彻底抛弃 `OFFSET`。不告诉数据库"跳过多少行"，而是告诉它"从哪一行之后开始找"——用上一页最后一条记录的排序键（如 `created_at` + `id`）作为游标。

```sql
-- 假设上一页最后一条记录的 created_at 和 id 已知
SELECT id, order_no, amount
FROM t_order
WHERE status = 1
  AND (created_at < '2026-12-19 10:00:00'
       OR (created_at = '2026-12-19 10:00:00' AND id < 10086))
ORDER BY created_at DESC, id DESC
LIMIT 20;
```

效果：无论翻到第几万页，都能通过 B+ 树直接定位起点，耗时恒定在几毫秒。**注意**：排序键组合必须唯一，若 `created_at` 有重复，必须加上 `id` 作第二排序键，否则会漏数据。

### 2.3 业务层限制与搜索引擎降级

- **限制最大页数**：在中间件或网关层直接拦截 `offset > 10000` 的请求。很多大厂（淘宝、百度）的搜索也只允许翻前 100 页。
- **引入 ES**：若业务确实需要海量数据的任意跳页与复杂检索，MySQL 已不适合，应把数据同步到 Elasticsearch 等专司检索的中间件。

## 3. 运维与开发避坑指南

- **联合索引的顺序**：对 `WHERE status = 1 ORDER BY created_at DESC`，索引应建为 `(status, created_at, id)`——等值条件在前、排序键在后，把主键 `id` 放进去能让游标分页成为完全的覆盖索引。
- **警惕 `COUNT(*)` 隐形杀手**：后台列表每翻页都带一个 `SELECT COUNT(*)`，千万级表上等于给数据库双份负载。建议把总数查询独立成单独接口，或列表接口只返回"是否有下一页"（用 `LIMIT size + 1` 判断）。
- **数据导出别用深分页**：用 `LIMIT offset, size` 循环拉百万级数据导出，越往后越慢，且并发修改会导致重复或遗漏。正确做法是**异步任务 + 游标分批拉取**。

### 验收问题（读完必须能答）

- [ ] 为什么加了索引、EXPLAIN 也走索引，深分页依然慢？慢的两笔主要开销是什么？
- [ ] `LIMIT 1000000, 20` 实际扫描多少行？被丢弃的部分发生在哪一层？
- [ ] 延迟关联为什么能提速，却又没有减少扫描行数？它消除的是哪一笔开销？
- [ ] 游标分页为什么耗时恒定？排序键不唯一时会出什么问题、如何解决？
- [ ] 三种方案分别适配什么业务交互？何时该直接降级到 ES？
- [ ] 联合索引 `(status, created_at, id)` 的字段顺序依据是什么？
