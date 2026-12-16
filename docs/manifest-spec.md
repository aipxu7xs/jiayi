# 加一清单 jiayi.json 编写规范（schema 1）

一个静态 JSON 链接，App 启动时拉一次，拿到**片源、首页置顶、品牌图、家长默认值、应用更新**全部下发内容。
服务端不需要任何接口，只要把这个文件放到 CDN 上。

- 文件地址：`https://xiaonian.xin/jiayi.json`（实际地址由构建时的 `local.properties` → `dpadtv.manifestUrl` 决定，随包内置，App 里不用手输；App 还会依次尝试「服务器地址 + /jiayi.json」）
- 编码：UTF-8 无 BOM
- Content-Type：`application/json`
- 体积：≤ 200KB
- 缓存：建议 `Cache-Control: max-age=60` 并返回 `ETag`（App 会带 `If-None-Match`，304 直接收工）
- **严禁放任何密钥、密码、Cookie、Token**
- `sourcesUrl` 不要指向清单自己：清单放在订阅地址上时，App 会跳过这次订阅拉取（避免空转），片源请写进 `sources` 数组或另放一个订阅地址

## 通用规则

1. 所有字段都可以缺省，缺省即「不下发」，App 保留本地值。
2. 未知字段一律忽略。**禁止复用旧字段名表达新含义**——改语义必须升 `schema`。
3. 单位写进字段名：`Ms`（毫秒）、`Mb`（MB）、`Minutes`（分钟）。
4. 时间用 ISO-8601 且带时区，例如 `2026-12-16T10:30:00+08:00`。
5. 每次改动都要更新 `updatedAt`。
6. 去重以 `url` 为准：同一个 `url` 出现两次，后面的覆盖前面的。
7. 图片与 APK 必须 `https`；采集源允许 `http`。

## 顶层字段

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `schema` | int | 是 | 当前固定为 `1` |
| `updatedAt` | string | 是 | 本次改动的 ISO-8601 时间 |
| `app` | object | 否 | 应用更新 |
| `sources` | array | 否 | 直接列出的片源 |
| `sourcesUrl` | string | 否 | 订阅文件地址（LibreTV 格式），App 会把它存成一条订阅并每次启动自动更新 |
| `liveSources` | array | 否 | 保留字段，当前不生效（客户端已移除直播入口） |
| `home` | object | 否 | 首页：推荐参数 + 置顶条目 |
| `branding` | object | 否 | 启动图、头像 |
| `parental` | object | 否 | 家长默认值（只给默认值，用户改过不覆盖） |
| `notice` | string | 否 | 首页公告，≤ 60 字纯文本，空串表示取消公告 |

## app（应用更新）

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `versionCode` | int | 是 | 必须与 APK 的 versionCode 一致 |
| `versionName` | string | 是 | 例如 `1.4.27-mod` |
| `url` | string | 是 | https 的 APK 直链 |
| `sha256` | string | 建议 | 64 位小写 hex |
| `force` | bool | 否 | 默认 `false`；`true` 时整页拦住不让「稍后」 |
| `minVersionCode` | int | 否 | 低于此版本的用户一律强制更新 |
| `changelog` | string | 否 | ≤ 200 字 |

`versionCode` 或 `url` 缺失时整段 `app` 作废（等于没下发更新）。

## sources[]（片源）

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `name` | string | 否 | 显示名，缺省用 url 的域名 |
| `url` | string | 是 | 片源地址，全表唯一 |
| `detail` | string | 否 | 备注 |
| `isAdult` | bool | 否 | 默认 `false` |
| `enabled` | bool | 否 | 默认 `true`，**只对新增源生效** |

合并规则：同 `url` 只更新 `name` / `detail` / `isAdult`，**保留用户本地自己关掉的启停状态**；
新 `url` 追加到末尾；**永远不会删除本地已有的源**（手动加的源不能因为清单变动而消失）。

## home（首页）

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `recommend.type` | string | 否 | 默认 `anime` |
| `recommend.tag` | string | 否 | 默认 `动漫` |
| `recommend.pageSize` | int | 否 | 默认 `48`，范围 12–100 |
| `pinned` | array | 否 | 置顶条目，**数组顺序即展示顺序**，最多 12 条 |

### pinned[]

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| `title` | string | 是 | 显示名，同时是默认搜索词 |
| `cover` | string | 是 | 2:3 竖版海报，建议 ≥ 456×684，https |
| `keyword` | string | 否 | 搜索关键词，缺省用 `title` |
| `hero` | string | 否 | 16:9 横版大图，缺省用 `cover` 裁切 |

缺 `title` 或 `cover` 的条目直接丢弃，不影响其它条目。置顶条目**只给片名和图，不放播放直链**——
播放仍然走「搜索 → 详情 → 选集」，这样换源不会让置顶变成死链。

## branding（品牌）

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `splash` | string | 启动图，16:9，建议 1920×1080，≤ 500KB，https |
| `avatar` | string | 头像，1:1，≥ 256×256，https |

`splash` 地址变了才会重新下载；给空串或删掉该段则退回内置插画。

## parental（家长默认值）

**只给默认值：用户在设置里改过某一项之后，清单永远不再覆盖它。**

| 字段 | 类型 | 默认 | 范围 |
| --- | --- | --- | --- |
| `dailyLimitMinutes` | int | 0（不限） | 0–600 |
| `cacheLimitMb` | int | 512 | 只能 256 / 512 / 1024 |
| `quiz.enabled` | bool | true | — |
| `quiz.firstMs` | int | 120000 | 30000–600000 |
| `quiz.everyMs` | int | 600000 | 120000–3600000 |
| `quiz.autoMs` | int | 7000 | 3000–15000 |

超出范围的值会被夹到边界；不在档位里的 `cacheLimitMb` 直接忽略。

## 校验与容错

- 单个字段非法 → 只忽略该字段，其它字段照常生效。
- 必填字段缺失 → 丢弃该元素（`sources[]` / `pinned[]`）或该段（`app` / `home` / `parental`）。
- 图片与 APK 下载后校验 `sha256`（给了才校验）。
- 整份解析失败（非 JSON、顶层不是 Object）→ **保留 last-good 缓存，不清空本地任何数据**。
- 断网、404、5xx → 同样保留 last-good，下次启动再试。

## 版本演进

1. **加字段**：直接加，老版本自动忽略。
2. **改语义或类型**：必须升 `schema`，并且新旧两个版本双写一段时间。
3. **删字段**：先停止下发并观察一个版本，确认没有客户端依赖后再从文档里删掉。

## 常见错误

- 在清单里放密钥、密码、Cookie。
- 指望改 `enabled` 远程打开用户已经关掉的源——不会生效，`enabled` 只对新增源起作用。
- `pinned` 塞 30 条——最多取前 12 条。
- `cover` 用 `http`——图片必须 https。
- 指望从清单里删掉某个源就能让用户端同步删除——客户端永不删本地源。
- 不升 `schema` 就把某个字段从 string 改成 int。

## 最小示例

```json
{
  "schema": 1,
  "updatedAt": "2026-12-16T10:30:00+08:00",
  "app": {
    "versionCode": 132,
    "versionName": "1.4.27-mod",
    "url": "https://xiaonian.xin/dl/jiayi-1.4.27-mod.apk",
    "force": false,
    "changelog": "支持清单下发片源与置顶"
  },
  "sourcesUrl": "https://xiaonian.xin/yuan",
  "home": {
    "recommend": { "type": "anime", "tag": "动漫", "pageSize": 48 },
    "pinned": [
      {
        "title": "小鸡JaKi在哪儿",
        "cover": "https://xiaonian.xin/img/pin/01.jpg",
        "keyword": "小鸡JaKi",
        "hero": "https://xiaonian.xin/img/pin/01-hero.jpg"
      }
    ]
  },
  "parental": {
    "dailyLimitMinutes": 0,
    "cacheLimitMb": 512,
    "quiz": { "enabled": true, "firstMs": 120000, "everyMs": 600000, "autoMs": 7000 }
  }
}
```
