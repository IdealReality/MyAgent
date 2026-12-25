package me.rerere.myagent.ui.pages.assistant

import me.rerere.myagent.data.datastore.Settings
import me.rerere.myagent.data.model.Assistant
import me.rerere.myagent.data.model.Tag
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class AssistantTagBindingTest {
    private val assistantId = Uuid.random()
    private val otherAssistantId = Uuid.random()

    private fun settings(
        bound: List<Uuid> = emptyList(),
        tags: List<Tag> = emptyList(),
    ) = Settings(
        assistants = listOf(
            Assistant(id = assistantId, name = "A", tags = bound),
            Assistant(id = otherAssistantId, name = "B", tags = listOf(tagX.id)),
        ),
        assistantTags = tags,
    )

    private val tagX = Tag(id = Uuid.random(), name = "existing")
    private val tagY = Tag(id = Uuid.random(), name = "new")

    /** 新建标签的完整路径：标签库多一条，同时本助手已经绑上它，标签不会因为「没人用」消失。 */
    @Test
    fun creatingATagBindsItInTheSameWrite() {
        val next = AssistantTagBinding.apply(
            settings = settings(bound = listOf(tagX.id), tags = listOf(tagX)),
            assistantId = assistantId,
            tagIds = listOf(tagX.id, tagY.id),
            tags = listOf(tagX, tagY),
        )

        assertEquals(listOf(tagX, tagY), next.assistantTags)
        assertEquals(
            listOf(tagX.id, tagY.id),
            next.assistants.first { it.id == assistantId }.tags,
        )
    }

    /** 解绑不能让标签从库里消失——库里的标签是手动建出来的，别的助手随时可能再选它。 */
    @Test
    fun unbindingKeepsTheTagInTheLibrary() {
        val next = AssistantTagBinding.apply(
            settings = settings(bound = listOf(tagX.id), tags = listOf(tagX)),
            assistantId = assistantId,
            tagIds = emptyList(),
            tags = listOf(tagX),
        )

        assertEquals(emptyList<Uuid>(), next.assistants.first { it.id == assistantId }.tags)
        assertEquals(listOf(tagX), next.assistantTags)
    }

    /** 库里不存在的 tag id 不写进助手绑定，避免出现「绑定了一个查不到的标签」的悬空状态。 */
    @Test
    fun unknownTagIdsAreDropped() {
        val next = AssistantTagBinding.apply(
            settings = settings(tags = listOf(tagX)),
            assistantId = assistantId,
            tagIds = listOf(tagX.id, tagY.id),
            tags = listOf(tagX),
        )

        assertEquals(listOf(tagX.id), next.assistants.first { it.id == assistantId }.tags)
    }

    @Test
    fun otherAssistantsAreUntouched() {
        val before = settings(bound = emptyList(), tags = listOf(tagX))
        val next = AssistantTagBinding.apply(
            settings = before,
            assistantId = assistantId,
            tagIds = listOf(tagX.id),
            tags = listOf(tagX),
        )

        assertEquals(
            before.assistants.first { it.id == otherAssistantId },
            next.assistants.first { it.id == otherAssistantId },
        )
    }
}
