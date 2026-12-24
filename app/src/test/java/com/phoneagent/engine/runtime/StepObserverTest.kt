package com.phoneagent.engine.runtime

import android.graphics.Bitmap
import com.phoneagent.data.prefs.AppSettings
import com.phoneagent.domain.model.ScreenSnapshot
import com.phoneagent.domain.model.UiElement
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 观察段执行器（StepObserver）的并行/复用回归：
 * - 页面语义指纹未变时复用上一帧标注与语义快照；
 * - 观察段并发预取的截图命中时不再重复抓帧；
 * - 截图编码预取只在「图真的会发给主模型」时触发。
 */
class StepObserverTest {

    private fun element(index: Int, label: String, clickable: Boolean = true) = UiElement(
        index = index,
        className = "android.widget.Button",
        type = "Button",
        text = label,
        x = index * 100 + 10,
        y = 20,
        left = index * 100 + 10,
        top = 20,
        right = index * 100 + 90,
        bottom = 80,
        clickable = clickable,
    )

    private fun snapshot(vararg labels: String) = ScreenSnapshot(
        packageName = "com.example.app",
        screenWidth = 1080,
        screenHeight = 1920,
        elements = labels.mapIndexed { i, l -> element(i, l) },
    )

    private fun settings(attachScreenshot: Boolean = false, enableExternalVision: Boolean = false) =
        AppSettings.Settings(
            attachScreenshot = attachScreenshot,
            enableExternalVision = enableExternalVision,
            smartVisionRoute = true,
        )

    @Test
    fun `页面未变时复用上一帧标注与语义快照`() = runTest {
        val observer = StepObserver(capture = { null }, log = { _, _ -> }, treeStats = { null })
        val first = observer.observe(1, snapshot("搜索"), settings())
        val second = observer.observe(2, snapshot("搜索"), settings())

        assertEquals(first.annotated.semanticIds, second.annotated.semanticIds)
        assertSame("复用标注应挂到当前快照实例上", second.annotated.snapshot, second.snapshot)
        assertEquals(
            "search_btn",
            second.semanticSnapshot.elements.first { it.text == "搜索" }.semanticId,
        )
    }

    @Test
    fun `页面变化时重新标注`() = runTest {
        val observer = StepObserver(capture = { null }, log = { _, _ -> }, treeStats = { null })
        val first = observer.observe(1, snapshot("搜索"), settings())
        val second = observer.observe(2, snapshot("设置"), settings())

        assertNotEquals(first.annotated.semanticIds, second.annotated.semanticIds)
        assertEquals(
            "settings_btn",
            second.semanticSnapshot.elements.first { it.text == "设置" }.semanticId,
        )
    }

    @Test
    fun `预取截图命中时不再重复抓帧并触发编码预取`() = runTest {
        var captures = 0
        val prefetched = mutableListOf<Bitmap>()
        val observer = StepObserver(
            capture = { captures++; null },
            log = { _, _ -> },
            treeStats = { null },
            mainSeesImage = { true },
            prefetchImage = { prefetched += it },
        )
        val shot = mockk<Bitmap> { every { isRecycled } returns false }
        val observation = observer.observe(
            1, snapshot("搜索"), settings(attachScreenshot = true), prefetchedShot = shot,
        )

        assertEquals("已有预取截图时不应再抓帧", 0, captures)
        assertSame(shot, observation.screenshot)
        assertEquals("图会发给主模型时应触发编码预取", listOf(shot), prefetched)
    }

    @Test
    fun `主模型不看图时不触发编码预取`() = runTest {
        var prefetched = 0
        val shot = mockk<Bitmap> { every { isRecycled } returns false }
        val observer = StepObserver(
            capture = { shot },
            log = { _, _ -> },
            treeStats = { null },
            mainSeesImage = { false },
            prefetchImage = { prefetched++ },
        )
        // 单元素页面：元素稀疏 → 必须截图（视觉兜底），但主模型不看图 → 不该编码预取
        val observation = observer.observe(1, snapshot("搜索"), settings(attachScreenshot = true))

        assertSame(shot, observation.screenshot)
        assertEquals("主模型不看图时不应预取编码", 0, prefetched)
    }

    @Test
    fun `复用路径与完整观察共用标注缓存`() = runTest {
        val observer = StepObserver(capture = { null }, log = { _, _ -> }, treeStats = { null })
        val full = observer.observe(1, snapshot("搜索"), settings())
        val (page, semantic) = observer.annotateReused(snapshot("搜索"))

        assertEquals(full.annotated.semanticIds, page.semanticIds)
        assertTrue(semantic.elements.any { it.semanticId == "search_btn" })
    }
}
