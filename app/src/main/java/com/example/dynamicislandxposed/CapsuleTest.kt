package com.example.dynamicislandxposed

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock

/**
 * 测试台的假数据与假媒体会话。
 *
 * 只做两件事：
 *  1. 生成一串「看起来像真通知」的内容：应用名、联系人、5 位数字正文；
 *  2. 在模块自己的进程里挂一个 MediaSession，让音乐岛能从真的会话链路取到歌名/歌手。
 *
 * 所有数据都带 [TAG] 标记，[clearSeed] 只清自己造的那些，不碰真实通知。
 */
object CapsuleTest {

    /** 假数据的身份证：正文里带这个前缀的才算是测试塞进去的 */
    const val TAG = "【测】"
    private const val KEY = "capsule_test"

    private val APPS = listOf(
        "com.tencent.mm" to "微信",
        "com.eg.android.AlipayGphone" to "支付宝",
        "com.taobao.taobao" to "淘宝",
        "com.sankuai.meituan" to "美团",
        "com.alibaba.android.rimet" to "钉钉",
        "com.tencent.mobileqq" to "QQ",
        "com.zhihu.android" to "知乎",
        "com.xingin.xhs" to "小红书",
        "com.ss.android.ugc.aweme" to "抖音",
        "com.netease.cloudmusic" to "网易云音乐"
    )

    private val CONTACTS = listOf("张伟", "李静", "王强", "赵敏", "刘洋", "陈晨", "周杰", "孙悦")

    private val SONGS = listOf("晴天", "起风了", "海阔天空", "夜空中最亮的星", "平凡之路", "光年之外")

    private var mediaSession: MediaSession? = null

    /** 5 位随机数字：所有胶囊的正文都用它，一眼能看出是不是测试内容 */
    fun digits5(): String = (10000..99999).random().toString()

    fun randomContact(): String = CONTACTS.random()

    fun randomSong(): String = SONGS.random()

    /** 已安装的应用优先：图标能出来，行看起来才像真的 */
    fun appPool(context: Context): List<Pair<String, String>> {
        val pm = context.packageManager
        val installed = APPS.filter { runCatching { pm.getPackageInfo(it.first, 0) }.isSuccess }
        return installed.ifEmpty { APPS }
    }

    private fun newMessage(pkg: String, appName: String): IslandMessage = IslandMessage(
        pkg = pkg,
        title = "$appName · ${randomContact()}",
        text = "$TAG${digits5()}",
        time = System.currentTimeMillis(),
        notifKey = KEY
    )

    /**
     * 铺 n 个应用，每个应用 [perApp] 个联系人。
     * 返回铺进去的 (包名, 应用名) 列表，联系人层要拿第一个应用去开。
     */
    fun seedApps(context: Context, apps: Int = 4, perApp: Int = 4): List<Pair<String, String>> {
        clearSeed(context)
        val pool = appPool(context).shuffled().take(apps)
        pool.forEach { (pkg, name) ->
            repeat(perApp) {
                // 同一个应用的多条：标题里的联系人不同，按联系人分组成小胶囊
                IslandInbox.add(
                    IslandMessage(
                        pkg = pkg,
                        title = "$name · ${randomContact()}",
                        text = "$TAG${digits5()}",
                        time = System.currentTimeMillis() - (0..4000L).random(),
                        // 每条一个独立 key：非聊天包同一个 key 会被并成一条
                        notifKey = "${KEY}_${pkg}_${System.nanoTime()}"
                    )
                )
            }
        }
        IslandInbox.persist(context)
        return pool
    }

    /** 单个应用铺 [perApp] 个联系人（联系人小胶囊那一键用） */
    fun seedContacts(context: Context, apps: Int = 1, perApp: Int = 4): List<Pair<String, String>> {
        return seedApps(context, apps = apps, perApp = perApp)
    }

    /** 清掉测试塞进去的消息，真实通知不动 */
    fun clearSeed(context: Context): Int {
        runCatching { IslandInbox.removeTagged(TAG) }
        IslandInbox.persist(context)
        return IslandInbox.size
    }

    fun newBigMessage(context: Context): IslandMessage {
        val (pkg, name) = appPool(context).random()
        return newMessage(pkg, name)
    }

    /**
     * 起一个真的 MediaSession（模块自己进程里）并取回它的控制器。
     * 拿不到控制器（通知使用权被关）就返回 null，调用方改走消息胶囊兜底。
     */
    fun startMusic(context: Context): MediaController? {
        val session = mediaSession ?: runCatching {
            MediaSession(context, "BubbleCapsuleTest").also { mediaSession = it }
        }.getOrNull() ?: return null
        runCatching {
            session.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, "${randomSong()} ${digits5()}")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, randomContact())
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, 246_000L)
                    .build()
            )
            session.setPlaybackState(
                PlaybackState.Builder()
                    .setState(PlaybackState.STATE_PLAYING, 32_000L, 1f)
                    .setActions(
                        PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
                            PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    )
                    .build()
            )
            session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            session.isActive = true
        }
        val mgr = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            ?: return null
        val comp = ComponentName(context, IslandNotificationListener::class.java)
        val sessions = runCatching { mgr.getActiveSessions(comp) }.getOrNull().orEmpty()
        return sessions.firstOrNull { it.packageName == context.packageName }
            ?: sessions.firstOrNull()
    }

    fun stopMusic() {
        runCatching {
            mediaSession?.isActive = false
            mediaSession?.release()
        }
        mediaSession = null
    }

    /** 通话计时的假起点：测试通话用「已接通」的样子展示也不至于算出天文数字 */
    fun now(): Long = SystemClock.elapsedRealtime()
}