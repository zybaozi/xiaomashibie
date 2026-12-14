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

    /** rgb 压缩进 IntArray: colors[(i*n+j)*3 + c]
     *  doubleMode = true 时为「双黄蛋」模式：每行/每列/每种颜色各 2 只，
     *  且任意两只不能相邻（含斜对角）——即 2-star Star Battle。 */
    fun solve(bmp: Bitmap, doubleMode: Boolean = false): Result? {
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

        // ---- 3) 棋盘定位：闭运算半径自适应 ----
        // 不同游戏格子间隙差异很大（8px ~ 40px+），从小到大尝试半径，
        // 取"近似方形 + 高实心度"候选中面积最大者（棋盘永远大于单格/局部块）
        val scale = w / 1216f
        var bestArea = -1L
        var bl = 0; var bt2 = 0; var br = 0; var bb = 0
        for (baseR in intArrayOf(4, 7, 12, 18, 26)) {
            val rad = Math.max(2, Math.round(baseR * scale))
            val closed = erode(dilate(mask, w, h, rad), w, h, rad)
            val colP = IntArray(w)
            val rowP = IntArray(h)
            for (y in 0 until h) {
                val row = y * w
                for (x in 0 until w) if (closed[row + x]) { colP[x]++; rowP[y]++ }
            }
            val lr = longestRun(colP) ?: continue
            val tb = longestRun(rowP) ?: continue
            val l = lr[0]; val r = lr[1]; val t = tb[0]; val b = tb[1]
            val bw = r - l; val bh = b - t
            if (minOf(bw, bh) < w * 0.10f) continue            // 太小，不是棋盘
            val aspect = bw / Math.max(bh, 1).toFloat()
            if (aspect < 0.6f || aspect > 1.7f) continue       // 非近似方形（如单行块）
            var cnt = 0
            for (y in t until b) {
                val row = y * w
                for (x in l until r) if (closed[row + x]) cnt++
            }
            if (cnt / (bw.toFloat() * bh) < 0.60f) continue    // 缝隙没桥接住，镂空
            val area = bw.toLong() * bh
            if (area > bestArea) { bestArea = area; bl = l; bt2 = t; br = r; bb = b }
        }
        if (bestArea < 0) return null

        // ---- 4) 饱和色精修：卡片阴影/白边是低饱和灰，会污染闭运算包围盒 ----
        var fx0 = 0; var fy0 = 0; var fx1 = -1; var fy1 = -1
        var satCnt = 0
        for (y in bt2 until bb) {
            val row = y * w
            for (x in bl until br) {
                val p = px[row + x]
                val rr = (p shr 16) and 0xFF; val gg = (p shr 8) and 0xFF; val bbv = p and 0xFF
                val mx = maxOf(rr, gg, bbv)
                val mn = minOf(rr, gg, bbv)
                if (mx > 0 && (mx - mn) * 255f / mx > 30f) {
                    if (satCnt == 0) { fx0 = x; fy0 = y; fx1 = x; fy1 = y }
                    else {
                        if (x < fx0) fx0 = x
                        if (x > fx1) fx1 = x
                        if (y < fy0) fy0 = y
                        if (y > fy1) fy1 = y
                    }
                    satCnt++
                }
            }
        }
        val l: Int; val t: Int; val r: Int; val b: Int
        if (satCnt > 100) { l = fx0; t = fy0; r = fx1 + 1; b = fy1 + 1 }
        else { l = bl; t = bt2; r = br; b = bb }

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
        // 单黄蛋：每行/列/色域 1 只；双黄蛋：各 2 只
        val quota = if (doubleMode) 2 else 1
        val sol = if (segOk) backtrack(rid, n, quota) else null
        if (sol == null) return null

        // ---- 结果 ----
        val pitchX = (r - l) / n.toFloat()
        val pitchY = (b - t) / n.toFloat()
        val xs = FloatArray(n) { l + pitchX * (it + 0.5f) }
        val ys = FloatArray(n) { t + pitchY * (it + 0.5f) }
        val sb = StringBuilder()
        if (doubleMode) sb.append("[双黄蛋 x2]\n")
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

    private fun profiles(mask: BooleanArray, w: Int,
                         l: Int, t: Int, r: Int, b: Int): Pair<FloatArray, FloatArray> {
        val col = FloatArray(r - l)
        val row = FloatArray(b - t)
        for (y in t until b) {
            val row0 = y * w
            for (x in l until r) {
                if (mask[row0 + x]) { col[x - l]++; row[y - t]++ }
            }
        }
        return col to row
    }

    /** 谷底计数：平滑后数投影低于 45% 动态阈值的谷段（格缝），
     *  要求 N-1 条缝等距（±25%）才可信 */
    private fun bestNByValleys(prof: FloatArray): Int? {
        val m = prof.size
        val sm = FloatArray(m)
        for (i in 0 until m) {
            val a = prof[if (i > 0) i - 1 else 0]
            val c = prof[if (i < m - 1) i + 1 else m - 1]
            sm[i] = (a + prof[i] + c) / 3f
        }
        var hi = Float.NEGATIVE_INFINITY
        var lo = Float.POSITIVE_INFINITY
        for (v in sm) { if (v > hi) hi = v; if (v < lo) lo = v }
        if (hi - lo < 1e-6f) return null
        val thr = lo + (hi - lo) * 0.45f
        val centers = ArrayList<Float>()
        var i = 0
        while (i < m) {
            if (sm[i] < thr) {
                var j = i
                while (j < m && sm[j] < thr) j++
                centers.add((i + j - 1) / 2f)
                i = j
            } else i++
        }
        if (centers.size < 2) return null
        val d = FloatArray(centers.size - 1)
        for (k in d.indices) d[k] = centers[k + 1] - centers[k]
        val sorted = d.clone(); Arrays.sort(sorted)
        val med = sorted[sorted.size / 2]
        if (med <= 0f) return null
        for (v in d) if (Math.abs(v - med) >= med * 0.25f) return null
        val n = centers.size + 1
        return if (n in 3..20) n else null
    }

    /** 对齐打分兜底：候选 N 下格心窗口均值应高、j*pitch 窗口均值应低。
     *  用均值而非 min/max——粗粒度错误候选的宽窗口总会罩住一条细缝，
     *  min 会误判，均值不会 */
    private fun bestNByAlign(prof: FloatArray): Int? {
        val size = prof.size
        var bestN = -1
        var bestScore = Float.NEGATIVE_INFINITY
        for (N in 3..20) {
            val pitch = size / N.toFloat()
            val wdw = Math.max(1, (pitch * 0.10f).toInt())
            var cellSum = 0f
            var boundSum = 0f
            for (j in 0 until N) {
                val pos = Math.round((j + 0.5f) * pitch)
                val lo = Math.max(0, pos - wdw); val hi = Math.min(size, pos + wdw + 1)
                if (hi > lo) {
                    var s = 0f
                    for (k in lo until hi) s += prof[k]
                    cellSum += s / (hi - lo)
                }
            }
            for (j in 1 until N) {
                val pos = Math.round(j * pitch)
                val lo = Math.max(0, pos - wdw); val hi = Math.min(size, pos + wdw + 1)
                if (hi > lo) {
                    var s = 0f
                    for (k in lo until hi) s += prof[k]
                    boundSum += s / (hi - lo)
                }
            }
            val score = cellSum / N - boundSum / (N - 1)
            if (score > bestScore) { bestScore = score; bestN = N }
        }
        return if (bestN in 3..20) bestN else null
    }

    private fun gridSize(mask: BooleanArray, w: Int, h: Int,
                         l: Int, t: Int, r: Int, b: Int): Int? {
        // 1) 谷底计数（等距约束）→ 2) 对齐打分 → 3) 段数投票
        val (col, row) = profiles(mask, w, l, t, r, b)
        val nx = bestNByValleys(col)
        val ny = bestNByValleys(row)
        if (nx != null && nx == ny) return nx
        val ax = bestNByAlign(col)
        val ay = bestNByAlign(row)
        if (ax != null && ax == ay) return ax
        // 3) 段数投票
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

    /**
     * 按行放置，每行 [quota] 只（1 = 普通模式，2 = 双黄蛋模式）。
     * 约束：
     *  - 每列恰好 quota 只；每种色域恰好 quota 只
     *  - 任意两只不能相邻（8 邻域）：同行/相邻行 |Δcol| <= 1 都不允许
     * 剪枝：放置一行后做容量检查——剩余行里每种色域/每列还能放下的
     *       数量必须 >= 还欠的数量，否则立即回溯。
     */
    private fun backtrack(rid: IntArray, n: Int, quota: Int): List<IntArray>? {
        val usedCol = IntArray(n)   // 每列已放数量
        val regCnt = IntArray(n)    // 每种色域已放数量
        val rowCols = Array(n) { IntArray(quota) { -1 } }
        val sol = ArrayList<IntArray>(n * quota)

        fun feasible(nextRow: Int): Boolean {
            // 色域容量：剩余可放格子数 >= 缺口
            for (r in 0 until n) {
                var need = quota - regCnt[r]
                if (need <= 0) continue
                var avail = 0
                for (row in nextRow until n) {
                    val base = row * n
                    for (c in 0 until n) {
                        if (rid[base + c] == r && usedCol[c] < quota) {
                            avail++
                            if (avail >= need) break
                        }
                    }
                    if (avail >= need) break
                }
                if (avail < need) return false
            }
            // 列容量：剩余行里该列仍可用的格子数 >= 缺口
            for (c in 0 until n) {
                var need = quota - usedCol[c]
                if (need <= 0) continue
                var avail = 0
                for (row in nextRow until n) {
                    if (regCnt[rid[row * n + c]] < quota) {
                        avail++
                        if (avail >= need) break
                    }
                }
                if (avail < need) return false
            }
            return true
        }

        fun solveRow(row: Int): Boolean {
            if (row == n) return true
            val chosen = IntArray(quota)

            fun choose(start: Int, depth: Int): Boolean {
                if (depth == quota) {
                    for (k in 0 until quota) {
                        val c = chosen[k]
                        usedCol[c]++; regCnt[rid[row * n + c]]++
                        rowCols[row][k] = c
                        sol.add(intArrayOf(row, c))
                    }
                    if (feasible(row + 1) && solveRow(row + 1)) return true
                    for (k in 0 until quota) {
                        val c = chosen[k]
                        usedCol[c]--; regCnt[rid[row * n + c]]--
                        rowCols[row][k] = -1
                        sol.removeAt(sol.size - 1)
                    }
                    return false
                }
                for (c in start until n) {
                    if (usedCol[c] >= quota) continue
                    if (regCnt[rid[row * n + c]] >= quota) continue
                    var ok = true
                    // 同行已选：不能相邻
                    for (k in 0 until depth) {
                        if (Math.abs(chosen[k] - c) <= 1) { ok = false; break }
                    }
                    // 上一行：斜/正相邻都不允许
                    if (ok && row > 0) {
                        for (k in 0 until quota) {
                            val pc = rowCols[row - 1][k]
                            if (pc >= 0 && Math.abs(pc - c) <= 1) { ok = false; break }
                        }
                    }
                    if (!ok) continue
                    chosen[depth] = c
                    if (choose(c + 1, depth + 1)) return true
                }
                return false
            }
            return choose(0, 0)
        }

        return if (solveRow(0)) sol else null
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
