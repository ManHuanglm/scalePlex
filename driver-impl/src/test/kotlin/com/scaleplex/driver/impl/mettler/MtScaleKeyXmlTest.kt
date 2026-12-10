package com.scaleplex.driver.impl.mettler

import com.scaleplex.core.model.PluItem
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import java.io.ByteArrayInputStream

class MtScaleKeyXmlTest {

    private val device = ScaleDevice(
        id = 7, name = "托利多1号", brand = ScaleBrand.METTLER_TOLEDO,
        model = "bCom", commType = com.scaleplex.core.model.CommType.TCP,
        ip = "192.168.3.50", port = 3001,
    )

    private fun parseXml(xml: String) =
        DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        }.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))

    @Test
    fun `task xml carries id type and device list file`() {
        val doc = parseXml(MtScaleKeyXml.buildTaskXml("T123", MtScaleKeyXml.TASK_TYPE_DOWNLOAD, "DeviceList.xml"))
        assertEquals("T123", doc.getElementsByTagName("TaskID").item(0).textContent)
        assertEquals("0", doc.getElementsByTagName("TaskType").item(0).textContent)
        assertEquals("DeviceList.xml", doc.getElementsByTagName("DataFile").item(0).textContent)
    }

    @Test
    fun `checkonline data file status decides online`() {
        // 真机捕获（2026-11-25）：3610 关机时 CommandResult 仍 Complete/OK/Succeeded=1，
        // 但 DataFile 内 CheckOnline/Status=-1 —— 唯一离线权威信号
        val taskResult = "<MTTaskResult><TaskStatus>Complete</TaskStatus><ReturnCode>OK</ReturnCode>" +
            "<ScaleResults><ScaleResult><DeviceID>2</DeviceID><TaskStatus>Complete</TaskStatus>" +
            "<ReturnCode>OK</ReturnCode><CommandResults><CommandResult>" +
            "<CommandText>CheckOnline</CommandText><TaskStatus>Complete</TaskStatus>" +
            "<Succeeded>1</Succeeded><ReturnCode>OK</ReturnCode>" +
            "<DataFile>GUID-1.xml</DataFile></CommandResult></CommandResults></ScaleResult></ScaleResults></MTTaskResult>"
        val offlineData = "<Data><CheckOnline><Status>-1</Status><Details><Detail><Type>0</Type>" +
            "<Status>-1</Status></Detail></Details></CheckOnline></Data>"
        val onlineData = "<Data><CheckOnline><Status>1</Status></CheckOnline></Data>"

        assertEquals("GUID-1.xml", MtScaleKeyXml.firstCommandDataFile(taskResult))
        assertEquals(-1, MtScaleKeyXml.parseCheckOnlineStatus(offlineData))
        assertEquals(1, MtScaleKeyXml.parseCheckOnlineStatus(onlineData))
        assertEquals(null, MtScaleKeyXml.parseCheckOnlineStatus("<Data></Data>"))
    }

    @Test
    fun `device list xml maps ip port model and command file`() {
        val doc = parseXml(MtScaleKeyXml.buildDeviceListXml(listOf(device), mapOf(7L to "Commands.xml")))
        assertEquals("7", doc.getElementsByTagName("DeviceID").item(0).textContent)
        assertEquals("bCom", doc.getElementsByTagName("ScaleType").item(0).textContent)
        val params = doc.getElementsByTagName("NetworkParams").item(0)
        assertEquals("192.168.3.50", params.attributes.getNamedItem("Address").nodeValue)
        assertEquals("3001", params.attributes.getNamedItem("Port").nodeValue)
        assertEquals("Commands.xml", doc.getElementsByTagName("DataFile").item(0).textContent)
    }

    @Test
    fun `item data xml encodes plu barcode name price and label format`() {
        val xml = MtScaleKeyXml.buildItemDataXml(
            listOf(PluItem(pluNo = 12, name = "苹果", nameEn = "Apple", unitPrice = 1130, usedByDate = 7, label1Format = 2)),
        )
        val doc = parseXml(xml)
        assertEquals("12", doc.getElementsByTagName("PLU").item(0).textContent)
        assertEquals("12", doc.getElementsByTagName("AlternativeItemID").item(0).textContent)
        val desc = doc.getElementsByTagName("Description").item(0)
        assertEquals("苹果", desc.textContent)
        assertEquals("ItemName", desc.attributes.getNamedItem("Type").nodeValue)
        val price = doc.getElementsByTagName("ItemPrice").item(0)
        assertEquals("11.30", price.textContent)
        assertEquals("KGM", price.attributes.getNamedItem("UnitOfMeasureCode").nodeValue)
        // 保质期 → Date BestBefore
        val date = doc.getElementsByTagName("Date").item(0)
        assertEquals("BestBefore", date.attributes.getNamedItem("Type").nodeValue)
        assertEquals("7", date.textContent)
        assertEquals("2", doc.getElementsByTagName("LabelFormatID").item(0).textContent)
    }

    @Test
    fun `count item uses PCS unit of measure`() {
        val xml = MtScaleKeyXml.buildItemDataXml(listOf(PluItem(pluNo = 1, name = "x", weightFlag = 1, unitPrice = 500)))
        val price = parseXml(xml).getElementsByTagName("ItemPrice").item(0)
        assertEquals("PCS", price.attributes.getNamedItem("UnitOfMeasureCode").nodeValue)
    }

    @Test
    fun `xml text nodes keep quotes literal but escape angle brackets`() {
        // MTScaleKey 的 XML 解析器不解码文本节点里的实体：&quot; 会被原样写进秤的品名
        val xml = MtScaleKeyXml.buildItemDataXml(listOf(PluItem(pluNo = 1, name = "A<B>\"C\"")))
        assertTrue(!xml.contains("<B>"))
        assertTrue(xml.contains("A&lt;B&gt;\"C\""))
        assertTrue(!xml.contains("&quot;"))
        assertEquals("A<B>\"C\"", MtScaleKeyXml.unescape("A&lt;B&gt;&quot;C&quot;"))
        assertEquals("A<B>\"C\"", MtScaleKeyXml.parseItemDataXml(
            """<Data><Item><PLU>1</PLU><Descriptions>""" +
                """<Description Language="zho" Type="ItemName">A&lt;B&gt;&quot;C&quot;</Description>""" +
                """</Descriptions></Item></Data>""",
        ).single().name)
    }

    @Test
    fun `preset data xml maps hotkeys to plu destinations`() {
        val xml = MtScaleKeyXml.buildPresetDataXml(
            listOf(PluItem(pluNo = 9, name = "香蕉", hotKey = 2), PluItem(pluNo = 8, name = "苹果", hotKey = 1)),
        )
        val doc = parseXml(xml)
        assertEquals("PresetDefinition", doc.getElementsByTagName("PresetDefinition").item(0).nodeName)
        assertEquals(2, doc.getElementsByTagName("PresetKey").length)
        assertEquals("8", doc.getElementsByTagName("PLU").item(0).textContent)
    }

    @Test
    fun `task result parser maps scale status to results`() {
        // 真机 RL00 结果字段：TaskStatus（非 Status）、ReturnCode 为 OK/Success
        val resultXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <MTTaskResult>
              <ScaleResult>
                <DeviceID>7</DeviceID>
                <ReturnCode>OK</ReturnCode>
                <TaskStatus>Complete</TaskStatus>
                <ProcessPercent>100</ProcessPercent>
                <CommandResults>
                  <CommandResult><CommandID>c1</CommandID><ReturnCode>OK</ReturnCode></CommandResult>
                </CommandResults>
              </ScaleResult>
              <ScaleResult>
                <DeviceID>8</DeviceID>
                <ReturnCode>ConnectError</ReturnCode>
                <TaskStatus>Error</TaskStatus>
                <ProcessPercent>0</ProcessPercent>
              </ScaleResult>
            </MTTaskResult>
        """.trimIndent()
        val results = MtScaleKeyXml.parseTaskResultXml(resultXml)
        assertEquals(2, results.size)
        assertEquals("OK", results[7L]?.returnCode)
        assertTrue(results[7L]!!.ok)
        assertTrue(!results[8L]!!.ok)
        assertEquals("ConnectError", results[8L]?.returnCode)
    }

    @Test
    fun `device time data xml carries adjust flag and iso time`() {
        val doc = parseXml(MtScaleKeyXml.buildDeviceTimeDataXml())
        assertEquals("True", doc.getElementsByTagName("DeviceTime").item(0).attributes.getNamedItem("AdjustTime").nodeValue)
        assertTrue(doc.getElementsByTagName("DeviceTime").item(1).textContent.matches(
            Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}"),
        ))
    }

    @Test
    fun `recalled item price parses without unit of measure attribute`() {
        // 真机 .233 回收结果：ItemPrice 不带 UnitOfMeasureCode，价格也不能丢
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <Data>
             <Item>
              <PLU>250</PLU>
              <Descriptions><Description Language="zho" Type="ItemName">测试商品</Description></Descriptions>
              <ItemPrices><ItemPrice Index="0" ValueTypeCode="BasePrice" Hide="false">15.5</ItemPrice></ItemPrices>
              <LabelFormats><LabelFormatID Index="0">1</LabelFormatID></LabelFormats>
             </Item>
            </Data>
        """.trimIndent()
        val items = MtScaleKeyXml.parseItemDataXml(xml)
        assertEquals(1, items.size)
        assertEquals(250, items[0].pluNo)
        assertEquals(1550L, items[0].unitPrice)
        assertEquals("测试商品", items[0].name)
    }

    @Test
    fun `scale type tokens normalize field model names`() {
        assertEquals("bCom", MtScaleKeyXml.scaleTypeOf("bCom"))
        assertEquals("bComS", MtScaleKeyXml.scaleTypeOf("bcoms"))
        assertEquals("bPlus", MtScaleKeyXml.scaleTypeOf("bplus"))
        assertEquals("RL00", MtScaleKeyXml.scaleTypeOf("rloo"))
        assertEquals("RL00", MtScaleKeyXml.scaleTypeOf("RL00"))
        assertEquals("bCom", MtScaleKeyXml.scaleTypeOf(""))
    }

    @Test
    fun `download commands delete before update and never clear whole table`() {
        val items = listOf(PluItem(pluNo = 250, name = "豌豆米", unitPrice = 1190))
        val xml = MtScaleKeyXml.buildCommandsXml(
            listOf(
                MtCommand(MtScaleKeyXml.CMD_ITEM, control = "Delete", dataFile = "Data_Delete.xml"),
                MtCommand(MtScaleKeyXml.CMD_ITEM, control = "Update", dataFile = "Data_Item.xml", clearData = false),
            ),
        )
        val doc = parseXml(xml)
        val controls = doc.getElementsByTagName("Control")
        assertEquals("Delete", controls.item(0).textContent)
        assertEquals("Update", controls.item(1).textContent)
        // ClearData=true 会清空整张 PLU 表，常规下发必须全程 false
        val clears = doc.getElementsByTagName("ClearData")
        assertEquals(2, clears.length)
        assertEquals("false", clears.item(0).textContent)
        assertEquals("false", clears.item(1).textContent)
        val del = MtScaleKeyXml.buildDeleteDataXml(items)
        assertTrue(del.contains("<Item><PLU>250</PLU></Item>"))
    }
}
