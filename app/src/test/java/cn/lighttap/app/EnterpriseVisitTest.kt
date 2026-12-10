package cn.lighttap.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class EnterpriseVisitTest {
    @Test fun staticAddressIsReadAndEmptyOrAmbiguousAddressesAreRejected() {
        val form = form("测试办公楼 2 层")
        assertEquals("测试办公楼 2 层", enterpriseAddress(form))
        assertThrows(VisitMismatch::class.java) { enterpriseAddress(form("")) }
        val duplicate = form.copy(nodes = form.nodes + UiNode("r/other", text = "地址：另一个地址"))
        assertThrows(VisitMismatch::class.java) { enterpriseAddress(duplicate) }
        assertNotEquals(enterpriseFormEvidence(form).recordKey,
            enterpriseFormEvidence(form("测试办公楼 2 层", "另一机构")).recordKey)
    }

    @Test fun addressWriteIgnoresInstitutionRefreshButRejectsAChangedSourceAddress() {
        val task = VisitTask.ENTERPRISE
        val address = "测试办公楼 2 层"
        val base = form(address)
        val before = base.copy(nodes = listOf(UiNode("r", bounds = UiBox(0, 0, 720, 1604))) + base.nodes.map {
            if (it.path == "r/checkValue") it.copy(text = "", bounds = UiBox(20, 600, 650, 660)) else it
        } + listOf(
            UiNode("r/descriptionValue", editable = true),
            UiNode("r/submit", text = "提交", clickable = true, bounds = UiBox(20, 1480, 700, 1540)),
        ))
        val contract = VisitContract(before.packageName)
        val field = contract.field(before, "检查地址")
        val current = field.copy(path = "r/newInput", bounds = UiBox(30, 610, 650, 670))
        val refreshed = before.copy(nodes = before.nodes.map { if (it == field) current else it } +
            UiNode("r/extra", text = "添加", clickable = true, bounds = UiBox(30, 700, 100, 740)))
        assertEquals(current, visitFieldForWrite(task, before, field, refreshed))
        assertTrue(task.samePage(before, refreshed))

        for ((path, text) in mapOf("r/name" to "组织机构名称：另一公司", "r/value" to "另一个地址")) {
            val changed = refreshed.copy(nodes = refreshed.nodes.map {
                if (it.path == path) it.copy(text = text) else it
            })
            assertFalse(task.samePage(before, changed))
            if (path == "r/value") {
                assertThrows(VisitMismatch::class.java) { visitFieldForWrite(task, before, field, changed) }
            } else {
                assertEquals(current, visitFieldForWrite(task, before, field, changed))
            }
        }
    }

    @Test fun enterpriseListUsesItsOwnTaskAndAssociation() {
        val tree = UiTree("fixture", 1, listOf(
            UiNode("r", bounds = UiBox(0, 0, 720, 1604)),
            UiNode("r/title", text = "测试市法人企业巡查走访任务"),
            UiNode("r/pending", text = "待办", selected = true, bounds = UiBox(0, 270, 360, 350)),
            UiNode("r/card", bounds = UiBox(20, 480, 700, 750)),
            UiNode("r/card/name", text = "机 构 名 称：测试商店"),
            UiNode("r/card/address", text = "机 构 地 址：示例街道 12 号"),
            UiNode("r/card/progress", text = "0/1"),
            UiNode("r/card/history", text = "走访记录", bounds = UiBox(320, 675, 490, 729), clickable = true),
            UiNode("r/card/visit", text = "走访", bounds = UiBox(507, 675, 678, 729), clickable = true),
        ))
        val action = checkNotNull(VisitTask.ENTERPRISE.visitButton(tree))
        assertEquals("示例街道 12 号", enterpriseListRecord(tree, action.bounds).address)
        assertNull(VisitTask.HOUSING.visitButton(tree))
        assertNull(VisitTask.POPULATION.visitButton(tree))
        assertFalse(VisitTask.ENTERPRISE.pendingPage(tree.copy(nodes = tree.nodes.drop(2))))
    }

    @Test fun flattenedCardsUseOnlyTheRowsBeforeTheirOwnButtons() {
        fun card(position: Int, offset: Int, address: String, progress: String) = listOf(
            UiNode("r/cards/name$position", text = "机构名称：示例店$position"),
            UiNode("r/cards/address$position", text = "机构地址：$address"),
            UiNode("r/cards/progress$position", text = progress),
            UiNode("r/cards/actions$position", bounds = UiBox(300, offset, 700, offset + 52)),
            UiNode("r/cards/actions$position/history", text = "走访记录", bounds = UiBox(320, offset, 495, offset + 52)),
            UiNode("r/cards/actions$position/visit", text = "走访", bounds = UiBox(508, offset, 680, offset + 52)),
        )
        val tree = UiTree("fixture", 1, listOf(
            UiNode("r"), UiNode("r/title", text = "示例市法人企业巡查走访任务"),
            UiNode("r/pending", text = "待办", selected = true), UiNode("r/cards"),
        ) + card(1, 580, "第一条地址", "0/1") + card(2, 850, "第二条地址", "1/2"))
        val action = tree.node("r/cards/actions2/visit").bounds
        assertEquals("第二条地址", enterpriseListRecord(tree, action).address)
        val completed = tree.copy(nodes = tree.nodes.map { if (it.path == "r/cards/progress2") it.copy(text = "2/2") else it })
        assertThrows(VisitMismatch::class.java) { enterpriseListRecord(completed, action) }
    }

    private fun form(address: String, name: String = "测试商店") = UiTree("fixture", 2, listOf(
        UiNode("r/title", text = "新增"),
        UiNode("r/history", text = "走访记录"),
        UiNode("r/name", text = "组织机构名称：$name"),
        UiNode("r/address", text = "地址", bounds = UiBox(18, 543, 175, 581)),
        UiNode("r/value", text = address, bounds = UiBox(180, 543, 400, 581)),
        UiNode("r/companion", text = "同行检查人"),
        UiNode("r/check", text = "检查地址"),
        UiNode("r/checkValue", text = "其他值", editable = true),
        UiNode("r/description", text = "走访描述"),
    ))
}
