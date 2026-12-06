package me.rerere.rikkahub.service.autochat

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException

/**
 * 判断一次主动消息失败是否为瞬时网络故障。
 *
 * 执行服务用它决定记录是保持 [me.rerere.rikkahub.data.model.AutoChatStatus.SCHEDULED]（可被
 * WorkManager 重试重新 claim），Worker 用它决定是否返回 Result.retry()。两处必须用同一套判定，
 * 否则会出现「Worker 要重试，但记录已是 FAILED、claim 失败」的死循环。
 *
 * 只把真正的瞬时故障（超时、连接失败）算进来。UnknownHostException（域名解析不到）在断网或
 * 代理异常时是持续状态，重试只会白白消耗模型额度，按非瞬时处理直接落终态。
 */
internal fun isTransientNetworkError(throwable: Throwable): Boolean {
    var current: Throwable? = throwable
    while (current != null) {
        if (current is SocketTimeoutException ||
            current is ConnectException ||
            current is NoRouteToHostException ||
            (current is IOException && current.message?.contains("timeout", ignoreCase = true) == true)
        ) {
            return true
        }
        current = current.cause
    }
    return false
}
