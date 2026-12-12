# 仪表天气推送（已调研，代码已回滚）

> 2026-12-05 写完一版，当天决定先不上。本文留下协议、接口和实现要点，方便以后直接接回去。v0.3.17 的定位回复不受影响。回滚之后，仪表的天气询问仍走原来的空应答 `0x00010631`，不会推天气。

---

## 1. 结论

- 手机没有公开的系统天气接口。原厂走的是高德天气。
- 不要打进高德 Android 搜索 SDK。设置里由用户填写的个人 Key 无法当作 SDK 清单里的 Key，而且 `com.amap.api:search:9.7.1` 是 778,848 字节、634 个类的 jar，没有 `.so`，release 又关了混淆，整包会进 `classes.dex`，APK 大约增加 0.4–0.7 MB。
- 用高德 Web 服务 HTTP。Key 必须是「Web 服务」类型。
- 不按车型分支。仪表发 `0x00010630` 就回空应答，再在 P2C 通道推 `0x00020340`。
- 先推实况，不带预报。`extensions=base` 有当前温度和湿度；`extensions=all` 只有预报，没有实况温度。
- Key 只在设置里验证成功后保存。没有定位时可以用北京（adcode `110000`）验证 Key，但仪表推送不能拿北京顶替。

SDH-827C53 实测大约每分钟和定位一起问一次天气（日志里是空应答 `PXC ack 0x00010631`）。

## 2. 协议

PXC 端口 10922。C2P 查询在同一条 socket 上用 `cmd + 1` 应答。主动推送走 `activePxcOutput`（`0x00020000` 那条通道）。`0x80xxxxxx` 和奇数应答不要再 ACK。

| 命令 | 值 | 方向 | 载荷 |
| :--- | :--- | :--- | :--- |
| `ECP_C2P_QUERY_WEATHER` | `0x00010630` | 仪表 → 手机 | 空 |
| 应答 | `0x00010631` | 手机 → 仪表 | 空。原厂 `process()` 只回调 `onReceiveQueryWeather`，应答本身不带天气 |
| `ECP_P2C_WEATHER_RESULT` | `0x00020340` | 手机 → 仪表 | UTF-8 JSON |

原厂 DA 产品只推 `DAWeatherManager.getWeatherJson` 的实况。非 DA 还会另发预报 `dateDetail`。`classes6.dex` 里 `AMapWeatherQuery$1$1.onWeatherResult`：`isDAProduct` 为真就发实况 JSON，否则再跑 `ForCastRunnable`。`DAWeatherManager` 在 `classes8.dex`。SDH-827C53 是 productType 3、sdk `0.9.30.1`。这一版只发实况字段，和 DA 路径一致。

实况字段顺序：

`city`, `province`, `temperature`, `weather`, `adCode`, `humidity`, `reportTime`, `windDirection`, `windPower`, `weatherIcon`

`weatherIcon` 是整数，不加引号。有预报时再追加 `dateDetail` 数组，每项：

`temperatureDay`, `temperatureNight`, `windDirection`, `windPower`, `date`, `week`, `weatherDay`, `weatherDayIcon`, `weatherNight`, `weatherNightIcon`

示例：

```json
{"city":"金寨县","province":"安徽","temperature":"18","weather":"晴","adCode":"341524","humidity":"40","reportTime":"2026-12-05 17:00:00","windDirection":"东北","windPower":"≤3","weatherIcon":1}
```

JSON 用手拼字符串。JVM 单元测试里的 `org.json` 是 Android 桩，一调用就抛，测试不要碰它。

## 3. 天气图标

对照原厂 `WeatherDataFormatter.getWeatherType`。空白是 32，对不上的是 33。反汇编把「雪 / 小雪」的字符串弄乱了，这两个按 19 处理。

| 图标 | 天气文案 |
| :--- | :--- |
| 1 | 晴 |
| 2 | 多云、少云、晴间多云 |
| 3 | 阴 |
| 4 | 有风、微风、和风、清风、平静 |
| 5 | 强风/劲风、疾风、烈风、风暴、狂暴风、飓风、热带风暴、大风 |
| 6 | 霾、中度霾 |
| 7 | 重度霾、严重霾 |
| 8 | 阵雨、强阵雨 |
| 9 | 雷阵雨、强雷阵雨 |
| 10 | 雷阵雨并伴有冰雹 |
| 11 | 雨、小雨、毛毛雨/细雨 |
| 12 | 中雨、小雨-中雨 |
| 13 | 大雨、中雨-大雨 |
| 14 | 暴雨、大雨-暴雨 |
| 15 | 暴雨-大暴雨、大暴雨 |
| 16 | 特大暴雨、大暴雨-特大暴雨 |
| 17 | 极端降雨 |
| 18 | 雨夹雪、阵雨夹雪、雨雪天气、冻雨 |
| 19 | 雪、小雪 |
| 20 | 阵雪 |
| 21 | 中雪、小雪-中雪 |
| 22 | 大雪、中雪-大雪 |
| 23 | 暴雪、大雪-暴雪 |
| 24 | 浮尘 |
| 25 | 扬沙、扬尘 |
| 26 | 沙尘暴、强沙尘暴 |
| 27 | 龙卷风 |
| 28 | 雾、轻雾 |
| 29 | 浓雾、大雾、强浓雾、特强浓雾 |
| 30 | 热 |
| 31 | 冷 |
| 32 | 空白 |
| 33 | 未知 |

## 4. HTTP

天气（和 SDK 共用额度）：

```text
GET https://restapi.amap.com/v3/weather/weatherInfo?key=&city={adcode}&extensions=base&output=JSON
```

定位转城市编码（基础 LBS，额度和天气分开）：

```text
GET https://restapi.amap.com/v3/geocode/regeo?key=&location={lng},{lat}&extensions=base&output=JSON
```

`status == "1"` 才算成功。`addressComponent.adcode` 是城市编码。直辖市的 `city` 可能是数组，只读 `adcode`。

错误文案：

| `info` | 提示 |
| :--- | :--- |
| `INVALID_USER_KEY` | Key 无效 |
| `USERKEY_PLAT_NOMATCH` | 这个 Key 不是「Web 服务」类型 |
| `DAILY_QUERY_OVER_LIMIT` / `USER_DAILY_QUERY_OVER_LIMIT` | 今天的调用次数已用完 |
| `ACCESS_TOO_FREQUENT` | 调用过于频繁 |
| 其他 | 原样显示 `info` |

超时 8 秒。连仪表 Wi-Fi Direct 时默认路由经常没有外网，所以从 `ConnectivityManager.allNetworks` 里挑 `INTERNET` 且 `VALIDATED` 的网络，蜂窝优先，再用 `Network.openConnection`。都没有才退回 `URL.openConnection`。`allNetworks` 在新 API 上已标过时，minSdk 26 仍要用。

### 额度和缓存

2025-05-20 计价：天气 30 元/万次，没有量级折扣。月免费额度：未认证 0；个人认证且非商用 5,000（认证起一年）；乘风企业 5,000；授权企业 9,000,000。Android SDK 和 Web API 共用天气额度。

仪表大约每分钟问一次。原厂按区县缓存大约两小时。这一版同样缓存 2 小时；定位相对上次移动达到 2 公里才重新做逆地理并刷新。一次移动最多一次逆地理加一次天气，之后的询问直接重发缓存 JSON。不要把 Key 写进日志。

## 5. 已写过、已撤掉的接法

设置页在通知卡片后面加过「仪表天气」：`tvWeatherKeyState`、`btnConfigWeatherKey`。未配置是灰色「未配置…」，验证通过是绿色「已验证。仪表询问天气时，按当前定位推送实况。」按钮文案在「配置并验证 Key」和「重新验证 Key」之间切换。

弹窗预填已保存的 Key，正向按钮「验证并保存」不自动关闭。验证中显示不可取消的「正在向高德查询天气…」。成功才写入 `AppPrefs.amapWebKey`（`amap_web_key`），标题「可以获取天气」，并带上城市、天气、温度。失败标题「暂时获取不到天气」，不覆盖旧 Key。已有 Key 时提供「清除」。

投屏服务收到 `0x00010630` 后：

1. 回空的 `0x00010631`，日志「PXC ack 0x00010631 (仪表请求天气)」。
2. 在 `Dispatchers.IO` 上查天气。
3. Key 为空只记一次「仪表请求天气，尚未配置高德 Key」。
4. 没有定位则失败「手机暂无定位，无法查询当地天气」，不查北京。
5. 逆地理失败则「根据当前定位没有查到城市编码」。
6. 成功后 `sendWeatherResult` 在 `activePxcOutput` 写 `CmdBaseHead(0x00020340, utf8)`，日志「PXC sent 0x00020340 (城市 天气 温度°C)」。通道还没就绪则「天气已查到，但仪表推送通道还没就绪」。

设置里的验证客户端和投屏服务里的客户端是两个实例，验证成功不会把缓存带进服务。服务第一次被询问时会自己做逆地理。没有定位时，验证仍用北京，成功文案后面加「（当前没有手机定位，用北京验证 Key）」。

当时改过、回滚时一并撤掉的文件：

- `app/src/main/java/com/ns125la/carwith/weather/AmapWeather.kt`
- `app/src/main/java/com/ns125la/carwith/weather/AmapWeatherClient.kt`
- `app/src/test/java/com/ns125la/carwith/weather/AmapWeatherTest.kt`
- `AppPrefs.kt`、`CarbitServer.kt`、`CastingForegroundService.kt`、`SettingsActivity.kt`、`activity_settings.xml` 里的天气相关改动

单元测试只覆盖图标、JSON 字段和错误文案翻译，`testDebugUnitTest` 已通过。没有装到手机，也没有打版本。
