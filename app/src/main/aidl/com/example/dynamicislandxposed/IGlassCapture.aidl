// Shizuku UserService 的跨进程接口：服务端跑在 shell 进程，客户端是 App。
//
// dev-816：返回类型从 Bitmap 改成 ParcelFileDescriptor。
// 原因一：binder 事务上限约 1MB，1080×2400 的原始像素有 10MB，直接传必炸。
// 原因二：PNG 编码本身要 200ms 以上，是上一版 358ms 的主要开销。
// 改成管道传原始像素：服务端把「12 字节头 + RGBA」写进 ashmem，客户端边读边解，
// 既绕开大小限制，也省掉编解码。
package com.example.dynamicislandxposed;

import android.os.ParcelFileDescriptor;

interface IGlassCapture {
    /**
     * 抓一帧整屏。
     * 管道内容：12 字节小端头（宽、高、pixelFormat）+ 宽*高*4 字节 RGBA_8888。
     * 失败返回 null。
     */
    ParcelFileDescriptor grab();

    /** 当前是哪个 uid 在跑（诊断用，应该看到 2000 = shell） */
    int uid();

    /**
     * dev-847：借 shell 身份执行一条查询命令（「抓系统日志」用）。
     * 返回合并后的 stdout+stderr 文本；超时会被中断并在末尾注明。
     */
    String exec(String cmd, int timeoutMs);

    void destroy();
}