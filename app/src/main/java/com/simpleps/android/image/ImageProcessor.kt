package com.simpleps.android.image

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 纯 Kotlin 图像处理（v4 高质量版）：颜色去背景、自动去背景、矩形抠图、笔刷抠图。
 * 不依赖 OpenCV，可离线运行。
 *
 * v4 关键改进（与 Windows 端算法对齐）：
 * - 背景种子只从**四角小块**取中位数（角落几乎总是背景），避免旧版用四边中点/
 *   整条边聚类导致主体贴边时种子被污染、整个主体被删光的致命 bug。
 * - **空间连通域**：只删除与画面四边连通的背景区，主体内部与背景同色的部分
 *   （白衬衫、浅色物体）不会被误删。
 * - Lab 感知色彩空间距离，比加权 RGB 更贴近人眼。
 * - 最大前景连通域清理 + 软边，去除孤立噪点、边缘更自然。
 */
object ImageProcessor {

    private const val MAX_SIDE = 1400
    /** 去背景算法的计算边长：在缩略图上算 alpha 再放大，显著提速。 */
    private const val WORK_SIDE = 900

    // ---------- Lab 色彩空间（对齐 OpenCV：L∈[0,255], a/b∈[0,255] 中心 128）----------
    private val gammaLut = FloatArray(256) { i ->
        val c = i / 255f
        if (c > 0.04045f) ((c + 0.055f) / 1.055f).pow(2.4f) else c / 12.92f
    }

    private fun rgbToLab(r: Int, g: Int, b: Int): FloatArray {
        val rf = gammaLut[r]; val gf = gammaLut[g]; val bf = gammaLut[b]
        var x = (rf * 0.4124f + gf * 0.3576f + bf * 0.1805f) / 0.95047f
        val y = (rf * 0.2126f + gf * 0.7152f + bf * 0.0722f)
        var z = (rf * 0.0193f + gf * 0.1192f + bf * 0.9505f) / 1.08883f
        fun f(t: Float): Float = if (t > 0.008856f) t.pow(1f / 3f) else 7.787f * t + 16f / 116f
        val fx = f(x); val fy = f(y); val fz = f(z)
        val L = (116f * fy - 16f) * 2.55f              // 0..255
        val a = 500f * (fx - fy) + 128f                 // 0..255
        val bb = 200f * (fy - fz) + 128f
        return floatArrayOf(L, a, bb)
    }

    private fun labDistance(a: FloatArray, l: Float, aa: Float, bb: Float): Float {
        val dl = a[0] - l; val da = a[1] - aa; val db = a[2] - bb
        return sqrt(dl * dl + da * da + db * db)
    }

    /** 限制图片边长，避免大图导致内存与速度问题。 */
    fun prepare(src: Bitmap): Bitmap {
        val m = max(src.width, src.height)
        if (m <= MAX_SIDE) return src.copy(Bitmap.Config.ARGB_8888, true)
        val s = MAX_SIDE.toFloat() / m
        return Bitmap.createScaledBitmap(
            src,
            max(1, (src.width * s).toInt()),
            max(1, (src.height * s).toInt()),
            true,
        )
    }

    private fun onWorkSize(src: Bitmap, block: (Bitmap) -> Bitmap): Bitmap {
        val m = max(src.width, src.height)
        if (m <= WORK_SIDE) return block(src)
        val s = WORK_SIDE.toFloat() / m
        val small = Bitmap.createScaledBitmap(
            src, max(1, (src.width * s).toInt()), max(1, (src.height * s).toInt()), true)
        val out = block(small)
        return Bitmap.createScaledBitmap(out, src.width, src.height, true)
    }

    private fun alphaFromDistance(d: Float, tolerance: Float, softness: Float): Int {
        val lo = max(0f, tolerance - softness)
        val hi = tolerance + softness
        val t = ((d - lo) / (hi - lo)).coerceIn(0f, 1f)
        return (255f * t * t * (3f - 2f * t)).toInt()
    }

    /** 盒式模糊（积分图，O(1)/像素），用于软化 alpha 边缘。 */
    private fun boxBlur(alpha: IntArray, w: Int, h: Int, radius: Int): IntArray {
        if (radius <= 0) return alpha
        val integral = IntArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var rowSum = 0
            for (x in 0 until w) {
                rowSum += alpha[y * w + x]
                integral[(y + 1) * (w + 1) + (x + 1)] = integral[y * (w + 1) + (x + 1)] + rowSum
            }
        }
        fun sum(x0: Int, y0: Int, x1: Int, y1: Int): Int {
            val xa = x0.coerceIn(0, w - 1); val xb = x1.coerceIn(0, w - 1)
            val ya = y0.coerceIn(0, h - 1); val yb = y1.coerceIn(0, h - 1)
            return integral[(yb + 1) * (w + 1) + (xb + 1)] - integral[ya * (w + 1) + (xb + 1)] -
                    integral[(yb + 1) * (w + 1) + xa] + integral[ya * (w + 1) + xa]
        }
        val out = IntArray(alpha.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val x0 = x - radius; val x1 = x + radius; val y0 = y - radius; val y1 = y + radius
                val xa = x0.coerceIn(0, w - 1); val xb = x1.coerceIn(0, w - 1)
                val ya = y0.coerceIn(0, h - 1); val yb = y1.coerceIn(0, h - 1)
                val n = (xb - xa + 1) * (yb - ya + 1)
                out[y * w + x] = sum(x0, y0, x1, y1) / n
            }
        }
        return out
    }

    /** 3x3 均值羽化。 */
    private fun feather(alpha: IntArray, w: Int, h: Int): IntArray = boxBlur(alpha, w, h, 1)

    /** 浮点积分图窗口求和（盒式滤波内核，O(1)/像素）。 */
    private fun boxSumF(src: FloatArray, w: Int, h: Int, radius: Int): FloatArray {
        val integ = FloatArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var row = 0f
            for (x in 0 until w) {
                row += src[y * w + x]
                integ[(y + 1) * (w + 1) + (x + 1)] = integ[y * (w + 1) + (x + 1)] + row
            }
        }
        fun rectSum(x0: Int, y0: Int, x1: Int, y1: Int): Float {
            val xa = x0.coerceIn(0, w - 1); val xb = x1.coerceIn(0, w - 1)
            val ya = y0.coerceIn(0, h - 1); val yb = y1.coerceIn(0, h - 1)
            return integ[(yb + 1) * (w + 1) + (xb + 1)] - integ[ya * (w + 1) + (xb + 1)] -
                    integ[(yb + 1) * (w + 1) + xa] + integ[ya * (w + 1) + xa]
        }
        val out = FloatArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            out[y * w + x] = rectSum(x - radius, y - radius, x + radius, y + radius)
        }
        return out
    }

    /** 3x3 腐蚀（用于求 matting 的确定前景/背景核心）。 */
    private fun erode3(src: IntArray, w: Int, h: Int, times: Int): IntArray {
        var cur = src
        repeat(times) {
            val out = IntArray(cur.size)
            for (y in 0 until h) for (x in 0 until w) {
                var m = 255
                for (dy in -1..1) for (dx in -1..1) {
                    val yy = y + dy; val xx = x + dx
                    val v = if (yy in 0 until h && xx in 0 until w) cur[yy * w + xx] else 0
                    if (v < m) m = v
                }
                out[y * w + x] = m
            }
            cur = out
        }
        return cur
    }

    /**
     * 局部颜色 matting：把硬二值 alpha 细化为半透明边缘（对齐 Windows v6）。
     * 仅对 trimap 未知带用局部前景/背景颜色最小二乘求 alpha，发丝/羽毛更自然。
     */
    private fun alphaMatting(src: Bitmap, alpha: IntArray, w: Int, h: Int,
                              radius: Int = 9, iters: Int = 2): IntArray {
        if (w < 8 || h < 8) return alpha
        val base = IntArray(alpha.size) { if (alpha[it] >= 128) 255 else 0 }
        val sfg = erode3(base, w, h, iters)
        val invBase = IntArray(base.size) { 255 - base[it] }
        val sbg = erode3(invBase, w, h, iters)

        val px = pixels(src)
        val chR = FloatArray(w * h); val chG = FloatArray(w * h); val chB = FloatArray(w * h)
        for (i in 0 until w * h) {
            chR[i] = Color.red(px[i]) / 255f
            chG[i] = Color.green(px[i]) / 255f
            chB[i] = Color.blue(px[i]) / 255f
        }
        val wf = FloatArray(w * h) { sfg[it] / 255f }
        val wb = FloatArray(w * h) { sbg[it] / 255f }
        val cf = boxSumF(wf, w, h, radius)
        val cb = boxSumF(wb, w, h, radius)
        for (i in 0 until w * h) { cf[i] = max(cf[i], 1e-4f); cb[i] = max(cb[i], 1e-4f) }

        val F = arrayOf(FloatArray(w * h), FloatArray(w * h), FloatArray(w * h))
        val B = arrayOf(FloatArray(w * h), FloatArray(w * h), FloatArray(w * h))
        val channels = arrayOf(chR, chG, chB)
        for (k in 0..2) {
            val weighted = FloatArray(w * h) { channels[k][it] * wf[it] }
            val numF = boxSumF(weighted, w, h, radius)
            val weightedB = FloatArray(w * h) { channels[k][it] * wb[it] }
            val numB = boxSumF(weightedB, w, h, radius)
            for (i in 0 until w * h) { F[k][i] = numF[i] / cf[i]; B[k][i] = numB[i] / cb[i] }
        }
        val out = IntArray(w * h)
        for (i in 0 until w * h) {
            if (sfg[i] > 0) { out[i] = 255; continue }
            if (sbg[i] > 0) { out[i] = 0; continue }
            var denom = 0f; var numer = 0f
            for (k in 0..2) {
                val d = F[k][i] - B[k][i]
                denom += d * d
                numer += (channels[k][i] - B[k][i]) * d
            }
            val a = if (denom < 1e-5f) base[i] / 255f else (numer / denom).coerceIn(0f, 1f)
            out[i] = (a * 255f).toInt()
        }
        return boxBlur(out, w, h, 1)
    }

    private fun compose(src: Bitmap, alpha: IntArray): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) px[i] = (alpha[i].coerceIn(0, 255) shl 24) or (px[i] and 0x00FFFFFF)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    private fun pixels(bmp: Bitmap): IntArray {
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return px
    }

    private fun colorOf(c: Int): IntArray = intArrayOf(Color.red(c), Color.green(c), Color.blue(c))

    /** 把整张图的 RGB 转成 Lab，返回 FloatArray（每像素 3 个值）。 */
    private fun toLab(px: IntArray): FloatArray {
        val out = FloatArray(px.size * 3)
        for (i in px.indices) {
            val c = px[i]
            val lab = rgbToLab(Color.red(c), Color.green(c), Color.blue(c))
            out[i * 3] = lab[0]; out[i * 3 + 1] = lab[1]; out[i * 3 + 2] = lab[2]
        }
        return out
    }

    /**
     * 从四角小块取背景种子（抗主体污染）：中位数 + 若干高频量化簇。
     * 每个种子是 Lab 三元组。
     */
    private fun cornerSeeds(lab: FloatArray, w: Int, h: Int): List<FloatArray> {
        val ch = max(3, (h * 0.06f).toInt())
        val cw = max(3, (w * 0.06f).toInt())
        val pts = ArrayList<Int>(ch * cw * 4)
        fun collect(x0: Int, y0: Int, x1: Int, y1: Int) {
            for (y in y0 until y1) for (x in x0 until x1) pts.add(y * w + x)
        }
        collect(0, 0, cw, ch); collect(w - cw, 0, w, ch)
        collect(0, h - ch, cw, h); collect(w - cw, h - ch, w, h)

        val seeds = ArrayList<FloatArray>()
        // 中位数
        val arrL = FloatArray(pts.size) { lab[pts[it] * 3] }
        val arrA = FloatArray(pts.size) { lab[pts[it] * 3 + 1] }
        val arrB = FloatArray(pts.size) { lab[pts[it] * 3 + 2] }
        arrL.sort(); arrA.sort(); arrB.sort()
        val mid = pts.size / 2
        seeds.add(floatArrayOf(arrL[mid], arrA[mid], arrB[mid]))

        // 高频量化簇（模拟 kmeans，取占比>=10% 的 bin 中心）
        val bins = HashMap<Int, Int>()
        for (i in pts) {
            val key = ((lab[i * 3].toInt() shr 4) shl 8) or
                      ((lab[i * 3 + 1].toInt() shr 4) shl 4) or (lab[i * 3 + 2].toInt() shr 4)
            bins[key] = (bins[key] ?: 0) + 1
        }
        val total = pts.size.toFloat()
        for ((key, cnt) in bins.entries.sortedByDescending { it.value }.take(4)) {
            if (cnt / total < 0.1f) continue
            val l = ((key shr 8) and 15) * 16 + 8f
            val a = ((key shr 4) and 15) * 16 + 8f
            val b = (key and 15) * 16 + 8f
            // 去重：与已有种子距离过近则跳过
            if (seeds.none { s -> labDistance(s, l, a, b) < 12f }) seeds.add(floatArrayOf(l, a, b))
            if (seeds.size >= 4) break
        }
        return seeds
    }

    /**
     * 与画面四边连通、且颜色接近任一背景种子的像素 mask。
     * 使用多尺度容差取并集，适应纯色与渐变背景。
     */
    private fun connectedBackground(lab: FloatArray, w: Int, h: Int,
                                    seeds: List<FloatArray>, tolerance: Float): BooleanArray {
        val bg = BooleanArray(w * h)
        val queue = IntArray(w * h)
        fun seedAt(i: Int): Boolean {
            if (bg[i]) return false
            var d = Float.MAX_VALUE
            for (s in seeds) d = min(d, labDistance(s, lab[i * 3], lab[i * 3 + 1], lab[i * 3 + 2]))
            return d < tolerance
        }
        var head = 0; var tail = 0
        fun push(i: Int) {
            if (seedAt(i)) { bg[i] = true; queue[tail++] = i }
        }
        for (x in 0 until w) { push(x); push((h - 1) * w + x) }
        for (y in 0 until h) { push(y * w); push(y * w + w - 1) }
        while (head < tail) {
            val i = queue[head++]
            val x = i % w; val y = i / w
            if (x > 0) push(i - 1)
            if (x < w - 1) push(i + 1)
            if (y > 0) push(i - w)
            if (y < h - 1) push(i + w)
        }
        return bg
    }

    /** 只保留最大的前景连通域，去除孤立噪点。 */
    private fun keepLargestComponent(alpha: IntArray, w: Int, h: Int): IntArray {
        val seen = BooleanArray(w * h)
        val queue = IntArray(w * h)
        var best = IntArray(0)
        var bestCount = 0
        for (start in 0 until w * h) {
            if (seen[start] || alpha[start] <= 128) continue
            var head = 0; var tail = 0
            val comp = ArrayList<Int>()
            seen[start] = true; queue[tail++] = start
            while (head < tail) {
                val i = queue[head++]
                comp.add(i)
                val x = i % w; val y = i / w
                fun add(j: Int) { if (!seen[j] && alpha[j] > 128) { seen[j] = true; queue[tail++] = j } }
                if (x > 0) add(i - 1)
                if (x < w - 1) add(i + 1)
                if (y > 0) add(i - w)
                if (y < h - 1) add(i + w)
            }
            if (comp.size > bestCount) { bestCount = comp.size; best = comp.toIntArray() }
        }
        if (bestCount == 0 || bestCount == w * h) return alpha
        val out = IntArray(w * h)
        for (i in best) out[i] = alpha[i]
        return out
    }

    // ---------------- 颜色去背景 ----------------
    fun removeByColor(
        src: Bitmap,
        samples: List<Pair<Int, Int>>,
        tolerance: Float = 45f,
        softness: Float = 14f,
    ): Bitmap = onWorkSize(src) { bmp ->
        val w = bmp.width; val h = bmp.height
        val px = pixels(bmp)
        val lab = toLab(px)
        val sx = w.toFloat() / src.width; val sy = h.toFloat() / src.height
        val seeds = ArrayList<FloatArray>()
        for ((x, y) in samples) {
            val xx = (x * sx).toInt().coerceIn(0, w - 1)
            val yy = (y * sy).toInt().coerceIn(0, h - 1)
            val i = yy * w + xx
            seeds.add(floatArrayOf(lab[i * 3], lab[i * 3 + 1], lab[i * 3 + 2]))
        }
        if (seeds.isEmpty()) return@onWorkSize bmp.copy(Bitmap.Config.ARGB_8888, true)

        val dist = FloatArray(w * h)
        for (i in 0 until w * h) {
            var d = Float.MAX_VALUE
            for (s in seeds) d = min(d, labDistance(s, lab[i * 3], lab[i * 3 + 1], lab[i * 3 + 2]))
            dist[i] = d
        }
        val alpha = IntArray(w * h) { alphaFromDistance(dist[it], tolerance, softness) }
        // 连通域保护：只删除与边缘连通的背景
        val bg = connectedBackground(lab, w, h, seeds, tolerance)
        for (i in 0 until w * h) if (bg[i]) alpha[i] = 0
        compose(bmp, feather(keepLargestComponent(featherThresh(alpha), w, h), w, h))
    }

    /** 把 alpha 二值化用于连通域筛选（半透明视为前景，避免误删边缘）。 */
    private fun featherThresh(alpha: IntArray): IntArray =
        IntArray(alpha.size) { if (alpha[it] >= 96) 255 else 0 }

    // ---------------- 自动去背景（v5：显著性 bbox + 双色模型）----------------

    /** 用行列投影估计主体包围盒（与四角背景色差异大的区域），四周留背景带。 */
    private fun estimateSubjectBbox(lab: FloatArray, w: Int, h: Int, bgSeed: FloatArray): Rect {
        val fg = BooleanArray(w * h)
        for (i in 0 until w * h) {
            fg[i] = labDistance(bgSeed, lab[i * 3], lab[i * 3 + 1], lab[i * 3 + 2]) > 38f
        }
        // 形态学闭运算（简化：3x3 膨胀后再腐蚀），连接零散前景
        fun dilate(src: BooleanArray): BooleanArray {
            val out = BooleanArray(src.size)
            for (y in 0 until h) for (x in 0 until w) {
                var hit = false
                for (dy in -1..1) { for (dx in -1..1) {
                    val yy = y + dy; val xx = x + dx
                    if (yy in 0 until h && xx in 0 until w && src[yy * w + xx]) { hit = true; break }
                }; if (hit) break }
                out[y * w + x] = hit
            }
            return out
        }
        fun erode(src: BooleanArray): BooleanArray {
            val out = BooleanArray(src.size)
            for (y in 0 until h) for (x in 0 until w) {
                var all = true
                for (dy in -1..1) { for (dx in -1..1) {
                    val yy = y + dy; val xx = x + dx
                    if (yy !in 0 until h || xx !in 0 until w || !src[yy * w + xx]) { all = false; break }
                }; if (!all) break }
                out[y * w + x] = all
            }
            return out
        }
        val closed = erode(dilate(fg))
        // 行列投影
        val rowCnt = IntArray(h); val colCnt = IntArray(w)
        for (y in 0 until h) for (x in 0 until w) {
            if (closed[y * w + x]) { rowCnt[y]++; colCnt[x]++ }
        }
        val rowTh = max(2, (w * 0.02f).toInt()); val colTh = max(2, (h * 0.02f).toInt())
        var top = -1; var bottom = -1
        for (y in 0 until h) if (rowCnt[y] >= rowTh) { if (top < 0) top = y; bottom = y }
        var left = -1; var right = -1
        for (x in 0 until w) if (colCnt[x] >= colTh) { if (left < 0) left = x; right = x }
        if (top < 0 || left < 0) return Rect((w * 0.06f).toInt(), (h * 0.06f).toInt(), (w * 0.94f).toInt(), (h * 0.94f).toInt())
        // 四周内缩留背景带（保证双色模型有背景样本）
        val mx = max((w * 0.04f).toInt(), 4); val my = max((h * 0.04f).toInt(), 4)
        var x0 = (left - mx).coerceAtLeast(0); var y0 = (top - my).coerceAtLeast(0)
        var x1 = (right + mx).coerceAtMost(w - 1); var y1 = (bottom + my).coerceAtMost(h - 1)
        if (x0 == 0 && x1 == w - 1) { x0 = (w * 0.06f).toInt(); x1 = (w * 0.94f).toInt() }
        if (y0 == 0 && y1 == h - 1) { y0 = (h * 0.06f).toInt(); y1 = (h * 0.94f).toInt() }
        return Rect(x0, y0, x1, y1)
    }

    /** 极简 k-means：把 Lab 像素聚成 k 个中心（GMM 的简化） */
    private fun kmeansCenters(data: List<FloatArray>, k: Int, iters: Int = 8): Array<FloatArray> {
        if (data.isEmpty()) return Array(1) { floatArrayOf(128f, 128f, 128f) }
        val kk = min(k, data.size)
        val centers = Array(kk) { data[(it.toDouble() * data.size / kk).toInt().coerceIn(data.indices)].copyOf() }
        val assign = IntArray(data.size)
        repeat(iters) {
            var changed = false
            for (i in data.indices) {
                var best = 0; var bd = Float.MAX_VALUE
                for (c in centers.indices) {
                    val d = labDistance(centers[c], data[i][0], data[i][1], data[i][2])
                    if (d < bd) { bd = d; best = c }
                }
                if (assign[i] != best) { assign[i] = best; changed = true }
            }
            val sums = Array(kk) { FloatArray(4) }
            for (i in data.indices) {
                val a = sums[assign[i]]
                a[0] += data[i][0]; a[1] += data[i][1]; a[2] += data[i][2]; a[3] += 1f
            }
            for (c in 0 until kk) if (sums[c][3] > 0) {
                centers[c][0] = sums[c][0] / sums[c][3]
                centers[c][1] = sums[c][1] / sums[c][3]
                centers[c][2] = sums[c][2] / sums[c][3]
            }
            if (!changed) return@repeat
        }
        return centers
    }

    /**
     * 矩形分割（简化 GrabCut）：框内=前景、框外=背景，各自 GMM(k-means) 建模，
     * 迭代重分类并用高斯平滑空间项。近似 OpenCV GrabCut 矩形模式。
     */
    private fun segmentByRect(lab: FloatArray, w: Int, h: Int, rect: Rect, tolerance: Float): IntArray {
        val l = rect.left.coerceIn(0, w - 1); val t = rect.top.coerceIn(0, h - 1)
        val r = rect.right.coerceIn(l + 1, w - 1); val b = rect.bottom.coerceIn(t + 1, h - 1)
        // 初始 label：框内前景、框外背景
        val label = BooleanArray(w * h)
        for (y in t until b) for (x in l until r) label[y * w + x] = true

        repeat(6) {
            val fgData = ArrayList<FloatArray>(); val bgData = ArrayList<FloatArray>()
            val step = max(1, (w * h) / 8000)
            for (i in 0 until w * h step step) {
                val p = floatArrayOf(lab[i * 3], lab[i * 3 + 1], lab[i * 3 + 2])
                if (label[i]) fgData.add(p) else bgData.add(p)
            }
            if (fgData.size < 5 || bgData.size < 5) return@repeat
            val fgC = kmeansCenters(fgData, 5)
            val bgC = kmeansCenters(bgData, 5)
            // 每像素到最近前景/背景中心之差
            val diff = FloatArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                val Lv = lab[i * 3]; val Av = lab[i * 3 + 1]; val Bv = lab[i * 3 + 2]
                var df = Float.MAX_VALUE; var db = Float.MAX_VALUE
                for (c in fgC) df = min(df, labDistance(c, Lv, Av, Bv))
                for (c in bgC) db = min(db, labDistance(c, Lv, Av, Bv))
                diff[i] = df - db
            }
            // 空间平滑（3x3 均值）
            val sm = FloatArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                var s = 0f; var n = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val yy = y + dy; val xx = x + dx
                    if (yy in 0 until h && xx in 0 until w) { s += diff[yy * w + xx]; n++ }
                }
                sm[y * w + x] = s / n
            }
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                label[i] = sm[i] < 0f
            }
            // 框外强制背景
            for (y in 0 until h) for (x in 0 until w) {
                if (x !in l until r || y !in t until b) label[y * w + x] = false
            }
        }
        return IntArray(w * h) { if (label[it]) 255 else 0 }
    }

    fun autoRemoveBackground(src: Bitmap, tolerance: Float = 40f): Bitmap = onWorkSize(src) { bmp ->
        val w = bmp.width; val h = bmp.height
        val px = pixels(bmp)
        val lab = toLab(px)
        // 四角中位数背景色
        val seeds = cornerSeeds(lab, w, h)
        val bgSeed = seeds[0]
        // 显著性 bbox + 双色模型分割（近似 GrabCut 矩形模式）
        val bbox = estimateSubjectBbox(lab, w, h, bgSeed)
        var alpha = segmentByRect(lab, w, h, bbox, tolerance)
        alpha = keepLargestComponent(alpha, w, h)
        // 局部颜色 matting 精细边缘（半透明过渡，发丝/羽毛更自然）
        alpha = alphaMatting(bmp, alpha, w, h)
        compose(bmp, alpha)
    }

    /** 矩形抠图：框外为背景，框内按与框外/框内颜色相似度分类 + 连通域清理 + 软边。 */
    fun rectCutout(src: Bitmap, rect: Rect, tolerance: Float = 50f): Bitmap {
        val bmp = src
        val w = bmp.width; val h = bmp.height
        val px = pixels(bmp)
        val lab = toLab(px)
        val l = rect.left.coerceIn(0, w - 1)
        val t = rect.top.coerceIn(0, h - 1)
        val r = rect.right.coerceIn(l + 1, w - 1)
        val b = rect.bottom.coerceIn(t + 1, h - 1)

        val bgColors = ArrayList<FloatArray>()
        val fgColors = ArrayList<FloatArray>()
        val ringStep = max(1, min(r - l, b - t) / 20)
        for (x in max(0, l - 20)..min(w - 1, r + 20) step ringStep) {
            if (x !in l..r) {
                bgColors.add(floatArrayOf(lab[(t * w + x) * 3], lab[(t * w + x) * 3 + 1], lab[(t * w + x) * 3 + 2]))
                bgColors.add(floatArrayOf(lab[(b * w + x) * 3], lab[(b * w + x) * 3 + 1], lab[(b * w + x) * 3 + 2]))
            }
        }
        for (y in max(0, t - 20)..min(h - 1, b + 20) step ringStep) {
            if (y !in t..b) {
                bgColors.add(floatArrayOf(lab[(y * w + l) * 3], lab[(y * w + l) * 3 + 1], lab[(y * w + l) * 3 + 2]))
                bgColors.add(floatArrayOf(lab[(y * w + r) * 3], lab[(y * w + r) * 3 + 1], lab[(y * w + r) * 3 + 2]))
            }
        }
        val cx0 = l + (r - l) / 3; val cx1 = l + (r - l) * 2 / 3
        val cy0 = t + (b - t) / 3; val cy1 = t + (b - t) * 2 / 3
        for (y in cy0..cy1 step max(1, (cy1 - cy0) / 12)) {
            for (x in cx0..cx1 step max(1, (cx1 - cx0) / 12)) {
                val i = y * w + x
                fgColors.add(floatArrayOf(lab[i * 3], lab[i * 3 + 1], lab[i * 3 + 2]))
            }
        }
        if (bgColors.isEmpty()) bgColors.add(floatArrayOf(255f, 128f, 128f))
        if (fgColors.isEmpty()) {
            val ci = ((t + b) / 2 * w + (l + r) / 2) * 3
            fgColors.add(floatArrayOf(lab[ci], lab[ci + 1], lab[ci + 2]))
        }

        val alpha = IntArray(w * h)
        for (y in t..b) {
            for (x in l..r) {
                val i = y * w + x
                var dbg = Float.MAX_VALUE; var dfg = Float.MAX_VALUE
                for (c in bgColors) dbg = min(dbg, labDistance(c, lab[i * 3], lab[i * 3 + 1], lab[i * 3 + 2]))
                for (c in fgColors) dfg = min(dfg, labDistance(c, lab[i * 3], lab[i * 3 + 1], lab[i * 3 + 2]))
                alpha[i] = if (dfg <= dbg + tolerance * 0.2f) 255 else 0
            }
        }
        return compose(bmp, boxBlur(keepLargestComponent(alpha, w, h), w, h, 1))
    }

    /** 笔刷抠图：根据前景/背景笔刷采样到的颜色分布分类其余像素。 */
    fun brushCutout(src: Bitmap, fgMask: Bitmap?, bgMask: Bitmap?, tolerance: Float = 50f): Bitmap {
        val bmp = src
        val w = bmp.width; val h = bmp.height
        val px = pixels(bmp)
        val lab = toLab(px)
        val fgPx = fgMask?.let { pixels(it) }
        val bgPx = bgMask?.let { pixels(it) }

        val fgColors = ArrayList<FloatArray>()
        val bgColors = ArrayList<FloatArray>()
        val sampleStep = max(1, (w * h) / 3000)
        if (fgPx != null) {
            for (i in px.indices step sampleStep) {
                if (Color.alpha(fgPx[i]) > 0) fgColors.add(floatArrayOf(lab[i * 3], lab[i * 3 + 1], lab[i * 3 + 2]))
            }
        }
        if (bgPx != null) {
            for (i in px.indices step sampleStep) {
                if (Color.alpha(bgPx[i]) > 0) bgColors.add(floatArrayOf(lab[i * 3], lab[i * 3 + 1], lab[i * 3 + 2]))
            }
        }
        if (fgColors.isEmpty()) fgColors.add(floatArrayOf(lab[(h / 2 * w + w / 2) * 3]))
        if (bgColors.isEmpty()) {
            for (p in intArrayOf(0, w - 1, (h - 1) * w, (h - 1) * w + w - 1))
                bgColors.add(floatArrayOf(lab[p * 3], lab[p * 3 + 1], lab[p * 3 + 2]))
        }

        val alpha = IntArray(px.size)
        for (i in px.indices) {
            var dbg = Float.MAX_VALUE; var dfg = Float.MAX_VALUE
            for (c in fgColors) dfg = min(dfg, labDistance(c, lab[i * 3], lab[i * 3 + 1], lab[i * 3 + 2]))
            for (c in bgColors) dbg = min(dbg, labDistance(c, lab[i * 3], lab[i * 3 + 1], lab[i * 3 + 2]))
            alpha[i] = if (dfg <= dbg + tolerance * 0.2f) 255 else 0
        }
        fgPx?.let { mask -> for (i in px.indices) if (Color.alpha(mask[i]) > 0) alpha[i] = 255 }
        bgPx?.let { mask -> for (i in px.indices) if (Color.alpha(mask[i]) > 0) alpha[i] = 0 }

        return compose(bmp, boxBlur(keepLargestComponent(alpha, w, h), w, h, 1))
    }
}
