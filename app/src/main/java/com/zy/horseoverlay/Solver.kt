package com.zy.horseoverlay

import android.graphics.Bitmap
import java.util.Arrays
import java.util.HashMap

/**
 * 小马放置求解器 —— 移植自 mark_horses.py
 * 流程: 背景色估计 → 前景掩码 → 闭运算连块 → 投影最长连续段定棋盘 →
 *       段数投票定阶数 → 格内众数采样 → 颜色聚类+连通拆分（泛洪兜底）→ 回溯求解
 */
object Solver {

    class Result(
        val n: Int,
        val xs: FloatArray,      // 每列格心 x（屏幕像素坐标）
        val ys: FloatArray,      // 每行格心 y
        val radius: Float,       // 标记半径
        val mapText: String,     // 色域分布图
        val points: List<IntArray>  // [row, col]（0 起）
    )

    private const val BG_DIFF2 = 40 * 40        // 与背景色距离平方阈值
    private const val JUMP_DIFF2 = 40 * 40      // 扫描线颜色跳变阈值平方

    /** rgb 压缩进 IntArray: colors[(i*n+j)*3 + c] */
    fun solve(bmp: Bitmap): Result? {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)

        // ---- 1) 背景色：全图边缘 10px 中值 ----
        val m = 2 * (w + h) * 10
        val rs = IntArray(m); val gs = IntArray(m); val bs = IntArray(m)
        var k = 0
        fun take(x: Int, y: Int) {
            val p = px[y * w + x]
            rs[k] = (p shr 16) and 0xFF; gs[k] = (p shr 8) and 0xFF; bs[k] = p and 0xFF; k++
        }
        for (y in 0 until 10) for (x in 0 until w) { take(x, y); take(x, h - 1 - y) }
        for (x in 0 until 10) for (y in 0 until h) { take(x, y); take(w - 1 - x, y) }
        Arrays.sort(rs, 0, k); Arrays.sort(gs, 0, k); Arrays.sort(bs, 0, k)
        val bgR = rs[k / 2]; val bgG = gs[k / 2]; val bgB = bs[k / 2]

        // ---- 2) 前景掩码 ----
        val mask = BooleanArray(w * h)
        for (i in 0 until w * h) {
            val p = px[i]
            val dr = ((p shr 16) and 0xFF) - bgR
            val dg = ((p shr 8) and 0xFF) - bgG
            val db = (p and 0xFF) - bgB
            mask[i] = dr * dr + dg * dg + db * db > BG_DIFF2
        }

        // ---- 3) 闭运算（可分离滑窗最大/最小），半径随分辨率缩放 ----
        val rad = (w / 1216f * 6f).toInt().coerceIn(3, 12)
        val closed = erode(dilate(mask, w, h, rad), w, h, rad)

        // ---- 4) 投影最长连续段 → 棋盘包围盒 ----
        val colP = IntArray(w)
        val rowP = IntArray(h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                if (closed[row + x]) { colP[x]++; rowP[y]++ }
            }
        }
        val lr = longestRun(colP) ?: return null
        val tb = longestRun(rowP) ?: return null
        val l = lr[0]; val r = lr[1]; val t = tb[0]; val b = tb[1]

        // ---- 5) 网格阶数 ----
        val n = gridSize(mask, w, h, l, t, r, b)
            ?: gridSizeTransitions(px, w, h, l, t, r, b)
            ?: return null

        // ---- 6) 格内众数采样 ----
        val colors = sampleColors(px, w, h, l, t, r, b, n)

        // ---- 7) 色域分割 ----
        val rid = IntArray(n * n)
        val segOk = clusterSegment(colors, n, rid) || floodSegment(colors, n, rid)

        // ---- 8) 回溯求解 ----
        val sol = if (segOk) backtrack(rid, n) else null
        if (sol == null) return null

        // ---- 结果 ----
        val pitchX = (r - l) / n.toFloat()
        val pitchY = (b - t) / n.toFloat()
        val xs = FloatArray(n) { l + pitchX * (it + 0.5f) }
        val ys = FloatArray(n) { t + pitchY * (it + 0.5f) }
        val sb = StringBuilder()
        for (i in 0 until n) {
            for (j in 0 until n) sb.append(('A' + rid[i * n + j]))
            sb.append('\n')
        }
        return Result(n, xs, ys, 0.30f * minOf(pitchX, pitchY), sb.toString(), sol)
    }

    // ================= 棋盘定位 =================

    private fun longestRun(proj: IntArray): IntArray? {
        var peak = 0
        for (v in proj) if (v > peak) peak = v
        val thr = peak * 0.5f
        var bestS = -1; var bestLen = 0; var s = -1
        for (i in proj.indices) {
            if (proj[i] > thr) {
                if (s < 0) s = i
            } else if (s >= 0) {
                val len = i - s
                if (len > bestLen) { bestS = s; bestLen = len }
                s = -1
            }
        }
        if (s >= 0 && proj.size - s > bestLen) { bestS = s; bestLen = proj.size - s }
        return if (bestLen > 0) intArrayOf(bestS, bestS + bestLen) else null
    }

    // ================= 阶数识别 =================

    /** FFT 谱峰法（只需 3..20 次 DFT 点积）：谱索引 k 对应周期 size/k，
     *  k 即网格阶数。对缝隙明暗/渐变/JPEG 噪声都鲁棒 */
    private fun gridSizeAutocorr(mask: BooleanArray, w: Int, h: Int,
                                 l: Int, t: Int, r: Int, b: Int): Int? {
        val bw = r - l
        val bh = b - t
        val col = FloatArray(bw)
        val row = FloatArray(bh)
        for (y in t until b) {
            val row0 = y * w
            for (x in l until r) {
                if (mask[row0 + x]) { col[x - l]++; row[y - t]++ }
            }
        }
        val nx = bestNBySpectrum(col)
        val ny = bestNBySpectrum(row)
        return if (nx != null && ny != null && nx == ny) nx else null
    }

    private fun bestNBySpectrum(prof: FloatArray): Int? {
        var sum = 0f
        for (v in prof) sum += v
        if (sum <= 0f) return null
        val mean = sum / prof.size
        var bestK = 0
        var bestAmp = 0f
        for (k in 3..20) {
            var re = 0f
            var im = 0f
            for (i in prof.indices) {
                val v = prof[i] - mean
                val ang = (2.0 * Math.PI * k * i / prof.size).toFloat()
                re += v * kotlin.math.cos(ang)
                im -= v * kotlin.math.sin(ang)
            }
            val amp = kotlin.math.sqrt(re * re + im * im)
            if (amp > bestAmp) { bestAmp = amp; bestK = k }
        }
        return if (bestK in 3..20) bestK else null
    }

    private fun gridSize(mask: BooleanArray, w: Int, h: Int,
                         l: Int, t: Int, r: Int, b: Int): Int? {
        // 1) 自相关谱峰法（对缝隙明暗/渐变最鲁棒）
        gridSizeAutocorr(mask, w, h, l, t, r, b)?.let { return it }
        // 2) 段数投票
        val votes = HashMap<Int, Int>()
        // 行方向（水平扫描）
        for (y in t until b) {
            var starts = 0
            var prev = false
            for (x in l until r) {
                val cur = mask[y * w + x]
                if (cur && !prev) starts++
                prev = cur
            }
            if (starts > 1) votes[starts] = (votes[starts] ?: 0) + 1
        }
        // 列方向
        for (x in l until r) {
            var starts = 0
            var prev = false
            for (y in t until b) {
                val cur = mask[y * w + x]
                if (cur && !prev) starts++
                prev = cur
            }
            if (starts > 1) votes[starts] = (votes[starts] ?: 0) + 1
        }
        var best = -1; var bestC = 0
        for ((v, c) in votes) if (c > bestC) { best = v; bestC = c }
        return if (best in 3..20) best else null
    }

    /** 无缝隙棋盘兜底：扫描线颜色跳变计数 */
    private fun gridSizeTransitions(px: IntArray, w: Int, h: Int,
                                    l: Int, t: Int, r: Int, b: Int): Int? {
        val votes = HashMap<Int, Int>()
        val bh = b - t; val bw = r - l
        fun dist2(p1: Int, p2: Int): Int {
            val dr = ((p1 shr 16) and 0xFF) - ((p2 shr 16) and 0xFF)
            val dg = ((p1 shr 8) and 0xFF) - ((p2 shr 8) and 0xFF)
            val db = (p1 and 0xFF) - (p2 and 0xFF)
            return dr * dr + dg * dg + db * db
        }
        for (k in 0 until 21) {
            val fy = 0.08f + 0.84f * k / 20f
            val y = t + (bh * fy).toInt().coerceIn(0, h - 1)
            var jumps = 0
            for (x in l + 1 until r) if (dist2(px[y * w + x - 1], px[y * w + x]) > JUMP_DIFF2) jumps++
            vote(votes, jumps + 1)
            val fx = 0.08f + 0.84f * k / 20f
            val x = l + (bw * fx).toInt().coerceIn(0, w - 1)
            jumps = 0
            for (yy in t + 1 until b) if (dist2(px[(yy - 1) * w + x], px[yy * w + x]) > JUMP_DIFF2) jumps++
            vote(votes, jumps + 1)
        }
        var best = -1; var bestC = 0
        for ((v, c) in votes) if (c > bestC) { best = v; bestC = c }
        return if (best in 3..20) best else null
    }

    private fun vote(votes: HashMap<Int, Int>, v: Int) {
        votes[v] = (votes[v] ?: 0) + 1
    }

    // ================= 颜色采样（格内众数量化色） =================

    private fun sampleColors(px: IntArray, w: Int, h: Int,
                             l: Int, t: Int, r: Int, b: Int, n: Int): FloatArray {
        val pitchX = (r - l) / n.toFloat()
        val pitchY = (b - t) / n.toFloat()
        val p = minOf(pitchX, pitchY)
        val rmin = p * 0.30f    // 排除中心：马匹图标 / 上次识别的红圆标记
        val rmax = p * 0.47f    // 排除角部：圆角格四角的背景
        val half = (p * 0.50f).toInt()
        val out = FloatArray(n * n * 3)
        val counter = HashMap<Int, Int>()
        for (i in 0 until n) {
            for (j in 0 until n) {
                counter.clear()
                val cy = t + pitchY * (i + 0.5f)
                val cx = l + pitchX * (j + 0.5f)
                val y0 = (cy.toInt() - half).coerceAtLeast(0)
                val y1 = (cy.toInt() + half).coerceAtMost(h)
                val x0 = (cx.toInt() - half).coerceAtLeast(0)
                val x1 = (cx.toInt() + half).coerceAtMost(w)
                for (yy in y0 until y1) {
                    val row = yy * w
                    for (xx in x0 until x1) {
                        val dx = xx + 0.5f - cx
                        val dy = yy + 0.5f - cy
                        val d = kotlin.math.sqrt(dx * dx + dy * dy)
                        if (d < rmin || d > rmax) continue
                        val pk = px[row + xx]
                        val key = (((pk shr 16) and 0xFF) / 8 shl 10) or
                                  (((pk shr 8) and 0xFF) / 8 shl 5) or
                                  ((pk and 0xFF) / 8)
                        counter[key] = (counter[key] ?: 0) + 1
                    }
                }
                if (counter.isNotEmpty()) {
                    var bk = 0; var bc = -1
                    for ((kk, cc) in counter) if (cc > bc) { bc = cc; bk = kk }
                    out[(i * n + j) * 3] = ((bk shr 10) and 0x1F) * 8f + 4f
                    out[(i * n + j) * 3 + 1] = ((bk shr 5) and 0x1F) * 8f + 4f
                    out[(i * n + j) * 3 + 2] = (bk and 0x1F) * 8f + 4f
                } else {
                    // 极小格子兜底：中心 5×5 均值
                    val cyi = cy.toInt().coerceIn(0, h - 1)
                    val cxi = cx.toInt().coerceIn(0, w - 1)
                    var rs = 0f; var gs = 0f; var bs = 0f; var cnt = 0
                    for (yy in (cyi - 2).coerceAtLeast(0)..(cyi + 2).coerceAtMost(h - 1)) {
                        for (xx in (cxi - 2).coerceAtLeast(0)..(cxi + 2).coerceAtMost(w - 1)) {
                            val pk = px[yy * w + xx]
                            rs += ((pk shr 16) and 0xFF); gs += ((pk shr 8) and 0xFF)
                            bs += (pk and 0xFF); cnt++
                        }
                    }
                    out[(i * n + j) * 3] = rs / cnt
                    out[(i * n + j) * 3 + 1] = gs / cnt
                    out[(i * n + j) * 3 + 2] = bs / cnt
                }
            }
        }
        return out
    }

    // ================= 色域分割 =================

    /** 优先：颜色聚类（小 ε）+ 同色簇空间连通拆分 */
    private fun clusterSegment(colors: FloatArray, n: Int, rid: IntArray): Boolean {
        var eps = 8
        while (eps <= 40) {
            if (clusterOnce(colors, n, eps, rid)) return true
            eps += 4
        }
        return false
    }

    private fun clusterOnce(colors: FloatArray, n: Int, eps: Int, rid: IntArray): Boolean {
        val reps = ArrayList<FloatArray>()
        val clusterIdx = IntArray(n * n)
        val members = ArrayList<MutableList<Int>>()
        for (c in 0 until n * n) {
            val cr = colors[c * 3]; val cg = colors[c * 3 + 1]; val cb = colors[c * 3 + 2]
            var best = -1; var bd = Float.MAX_VALUE
            for (i in reps.indices) {
                val rp = reps[i]
                val d = (cr - rp[0]) * (cr - rp[0]) + (cg - rp[1]) * (cg - rp[1]) +
                        (cb - rp[2]) * (cb - rp[2])
                if (d < bd) { bd = d; best = i }
            }
            if (best == -1 || bd >= eps * eps) {
                reps.add(floatArrayOf(cr, cg, cb))
                members.add(mutableListOf(c))
                best = reps.size - 1
            } else {
                val rp = reps[best]; val cnt = members[best].size
                rp[0] = (rp[0] * cnt + cr) / (cnt + 1)   // 增量均值抗渐变
                rp[1] = (rp[1] * cnt + cg) / (cnt + 1)
                rp[2] = (rp[2] * cnt + cb) / (cnt + 1)
                members[best].add(c)
            }
            clusterIdx[c] = best
        }
        return splitConnected(clusterIdx, members, n, rid)
    }

    /** 同色簇 → 空间连通分量；总数等于 n 返回 true */
    private fun splitConnected(clusterIdx: IntArray, members: List<List<Int>>,
                               n: Int, rid: IntArray): Boolean {
        rid.fill(-1)
        var cur = 0
        for (cells in members) {
            val set = HashSet(cells)
            while (set.isNotEmpty()) {
                val seed = set.iterator().next()
                set.remove(seed)
                rid[seed] = cur
                val dq = ArrayDeque<Int>()
                dq.addLast(seed)
                while (dq.isNotEmpty()) {
                    val c = dq.removeFirst()
                    val y = c / n; val x = c % n
                    if (x > 0 && set.remove(c - 1)) { rid[c - 1] = cur; dq.addLast(c - 1) }
                    if (x < n - 1 && set.remove(c + 1)) { rid[c + 1] = cur; dq.addLast(c + 1) }
                    if (y > 0 && set.remove(c - n)) { rid[c - n] = cur; dq.addLast(c - n) }
                    if (y < n - 1 && set.remove(c + n)) { rid[c + n] = cur; dq.addLast(c + n) }
                }
                cur++
            }
        }
        return cur == n
    }

    /** 兜底：泛洪 + 阈值自动搜索 */
    private fun floodSegment(colors: FloatArray, n: Int, rid: IntArray): Boolean {
        var thr = 12
        while (thr <= 60) {
            if (floodOnce(colors, n, thr, rid)) return true
            thr += 2
        }
        floodOnce(colors, n, 30, rid)  // 全不命中时用中值阈值给出参考结果
        return false
    }

    private fun floodOnce(colors: FloatArray, n: Int, thr: Int, rid: IntArray): Boolean {
        rid.fill(-1)
        val t2 = thr * thr
        var cur = 0
        val dq = ArrayDeque<Int>()
        for (seed in 0 until n * n) {
            if (rid[seed] != -1) continue
            rid[seed] = cur
            dq.clear(); dq.addLast(seed)
            while (dq.isNotEmpty()) {
                val c = dq.removeFirst()
                val y = c / n; val x = c % n
                for (nb in neighbors(c, y, x, n)) {
                    if (rid[nb] != -1) continue
                    val dr = colors[nb * 3] - colors[c * 3]
                    val dg = colors[nb * 3 + 1] - colors[c * 3 + 1]
                    val db = colors[nb * 3 + 2] - colors[c * 3 + 2]
                    if (dr * dr + dg * dg + db * db < t2) { rid[nb] = cur; dq.addLast(nb) }
                }
            }
            cur++
        }
        return cur == n
    }

    private fun neighbors(c: Int, y: Int, x: Int, n: Int): IntArray {
        val list = ArrayList<Int>(4)
        if (x > 0) list.add(c - 1)
        if (x < n - 1) list.add(c + 1)
        if (y > 0) list.add(c - n)
        if (y < n - 1) list.add(c + n)
        val a = IntArray(list.size)
        for (i in list.indices) a[i] = list[i]
        return a
    }

    // ================= 回溯求解 =================

    private fun backtrack(rid: IntArray, n: Int): List<IntArray>? {
        val usedCol = BooleanArray(n)
        val usedReg = BooleanArray(n)
        val sol = ArrayList<IntArray>()

        fun bt(row: Int): Boolean {
            if (row == n) return true
            for (c in 0 until n) {
                if (usedCol[c] || usedReg[rid[row * n + c]]) continue
                if (sol.isNotEmpty() && Math.abs(sol[sol.size - 1][1] - c) <= 1) continue
                usedCol[c] = true; usedReg[rid[row * n + c]] = true
                sol.add(intArrayOf(row, c))
                if (bt(row + 1)) return true
                sol.removeAt(sol.size - 1)
                usedCol[c] = false; usedReg[rid[row * n + c]] = false
            }
            return false
        }
        return if (bt(0)) sol else null
    }

    // ================= 形态学（可分离滑窗） =================

    private fun dilate(src: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
        val tmp = BooleanArray(src.size)
        for (y in 0 until h) {
            val row = y * w
            var trues = 0
            for (i in 0 until minOf(r, w)) if (src[row + i]) trues++  // 初始窗口 [0, r-1]
            for (x in 0 until w) {
                if (x + r < w && src[row + x + r]) trues++
                if (x - r - 1 >= 0 && src[row + x - r - 1]) trues--
                tmp[row + x] = trues > 0
            }
        }
        val out = BooleanArray(src.size)
        for (x in 0 until w) {
            var trues = 0
            for (i in 0 until minOf(r, h)) if (tmp[i * w + x]) trues++
            for (y in 0 until h) {
                if (y + r < h && tmp[(y + r) * w + x]) trues++
                if (y - r - 1 >= 0 && tmp[(y - r - 1) * w + x]) trues--
                out[y * w + x] = trues > 0
            }
        }
        return out
    }

    private fun erode(src: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
        val tmp = BooleanArray(src.size)
        for (y in 0 until h) {
            val row = y * w
            var trues = 0
            for (i in 0 until minOf(r, w)) if (src[row + i]) trues++
            for (x in 0 until w) {
                if (x + r < w && src[row + x + r]) trues++
                if (x - r - 1 >= 0 && src[row + x - r - 1]) trues--
                val win = minOf(x + r, w - 1) - (x - r).coerceAtLeast(0) + 1
                tmp[row + x] = trues == win
            }
        }
        val out = BooleanArray(src.size)
        for (x in 0 until w) {
            var trues = 0
            for (i in 0 until minOf(r, h)) if (tmp[i * w + x]) trues++
            for (y in 0 until h) {
                if (y + r < h && tmp[(y + r) * w + x]) trues++
                if (y - r - 1 >= 0 && tmp[(y - r - 1) * w + x]) trues--
                val win = minOf(y + r, h - 1) - (y - r).coerceAtLeast(0) + 1
                out[y * w + x] = trues == win
            }
        }
        return out
    }
}
