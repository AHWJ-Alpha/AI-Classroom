package com.aiclassroom.classroom.event

import com.aiclassroom.classroom.domain.*
import com.aiclassroom.classroom.repository.ClassroomStore

/**
 * 事件 outbox。
 *
 * 唯一的写入约定：**先落库，再投递**。
 * 投递由宿主（打开着的那个对话）完成，成功后把事件标成 DELIVERED；
 * 中途崩溃时事件仍是 PENDING，下次启动继续投，且因 eventId 固定不会重复。
 */
object EventOutbox {

    /** 入队。同一 eventId 只保留一条 —— 这是幂等的第一道闸。 */
    fun enqueue(store: ClassroomStore, event: ClassroomEvent): Boolean {
        if (store.event(event.eventId) != null) return false
        store.saveEvent(event)
        return true
    }

    fun markDelivered(store: ClassroomStore, eventId: String) {
        val event = store.event(eventId) ?: return
        if (event.delivery == DeliveryState.DELIVERED) return
        store.saveEvent(event.copy(delivery = DeliveryState.DELIVERED))
    }

    /** 该对话里还没投递的事件，按时间先后。 */
    fun pending(store: ClassroomStore, sourceConversationId: String): List<ClassroomEvent> =
        store.pendingEvents(sourceConversationId)

    /**
     * 稳定的 eventId：同一项目、同一正式版本、同一类型只对应一张卡。
     *
     * 以前用 runId 做键，而每次点生成、每次恢复都会新建 run，
     * 于是同一个失败会反复刷进对话：真机上看到 FAILED ver=4 出现两次
     * （两个不同 run）、ver=1..6 各来一张，用户每次进对话都被这堆失败卡糊一脸。
     *
     * 用「版本 + 类型」做键：同一版本只提示一次。真要让用户重试后再看结果，
     * 成功提交会让 workVersion 递增，自然又是一张新卡。
     */
    fun eventIdOf(
        runId: RunId?,
        projectId: ProjectId,
        type: EventType,
        workVersion: Int = 0,
    ): String = projectId.value + "|" + workVersion + "|" + type.name
}
