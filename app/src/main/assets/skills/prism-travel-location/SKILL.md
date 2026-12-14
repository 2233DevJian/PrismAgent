---
name: prism-travel-location
description: 按需获取手机的一次位置观测与误差，查询地点，按指定交通方式在地图中核验路线。
---

# 位置、地点和路线

查询附近位置前先确认任务确实需要本人坐标，保持 Prism 在前台并获得焦点。用 `get_current_location()` 一次读取 `latitude`、`longitude`、`observedAt`、`ageMillis`、`permission` 和 `horizontalAccuracyMeters`。报告观测时刻和水平误差；`coarse` 指用户授予大致位置，误差为 null 时写“未提供”。勿将粗略点位精确到楼栋或房号。用户只问某个地址时可直接查地点。

`open_map(query)` 把地址、地名或纬经度交给本机地图，出现同名地点时先按城市、街道区分。用 `open_directions(destination, mode)` 时目的地将交给 Google Maps；支持 `driving`、`walking`、`bicycling`、`transit`。用户未指定方式且不同方式会影响结论时先确认。不要擅自分享当前坐标。

`launch_requested` 只说明 Android 接收了启动请求。调用 `foreground_app()` 后用 `read_screen(packageName)` 检查地图可见的目的地、交通方式、出发地和路线。报告实际显示的距离、预计时长和观测时间；地图未给出数值时只报告打开情况。设备要求开启定位或更改授权时交由用户决定。
