# 校园拼车 / 顺风车系统

课程设计：Java 控制台外的移动端系统。后端纯 JDK 17（`com.sun.net.httpserver`），
数据库 SQLite（sqlite-jdbc），前端是手机浏览器打开的响应式网页。

## 题目说明

表里已经有人做的系统（外卖、二手、自习室、共享雨伞、失物招领等）都避开了，
本系统做的是**拼车/顺风车**：司机发车、乘客找车申请、车主审批、座位与费用分摊。

## 功能

- 注册 / 登录（手机号 + 密码，密码加盐 SHA-256，登录态是 Bearer token）
- 发车：出发地、目的地、出发时间、空位数、每人费用、备注
- 找车：按出发地 / 目的地 / 日期筛选，只列未来还能上的车
- 申请捎车：不能申请自己的车、不能重复申请、满员/取消的车不能申请
- 车主审批：同意扣一个座位（满了自动置 full），拒绝不改座位
- 我的：我发布的（含待处理申请数）、我申请的（状态：待同意/已同意/已拒绝/已取消）
- 取消：车主取消 → 待处理申请全变"已拒绝"；乘客取消已同意 → 座位退回
- 首页统计：今日车、可拼车、用户数

## 目录

```
src/Main.java      服务端（路由 + 业务 + SQLite DAO）
web/index.html     移动端页面（无框架，原生 JS）
lib/               sqlite-jdbc、gson
build.sh           编译
run.sh             启动
```

## 跑起来

```sh
./build.sh
./run.sh            # 默认 http://127.0.0.1:8099
```

浏览器打开 `http://127.0.0.1:8099`，手机和电脑都能用（页面是移动优先）。

## 数据表

- `users(id, phone, name, salt, pwd, created_at)`
- `rides(id, driver_id, from_place, to_place, depart_time, seats, seats_left, fare, note, status, created_at)`
- `applications(id, ride_id, passenger_id, status, created_at)`，`UNIQUE(ride_id, passenger_id)`

## 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | /api/register | 手机号、名字、密码 |
| POST | /api/login | 登录，返回 token |
| GET | /api/me | 当前用户 |
| GET | /api/stats | 首页统计 |
| GET | /api/rides?from=&to=&date= | 找车 |
| POST | /api/rides | 发车 |
| GET | /api/rides/mine | 我发布的 |
| GET | /api/rides/{id} | 车详情 + 全部申请 |
| POST | /api/rides/{id}/apply | 申请捎车 |
| POST | /api/rides/{id}/cancel | 车主取消 |
| GET | /api/applications/mine | 我申请的 |
| POST | /api/applications/{id}/decide | 车主同意/拒绝 |
| POST | /api/applications/{id}/cancel | 乘客取消申请 |
