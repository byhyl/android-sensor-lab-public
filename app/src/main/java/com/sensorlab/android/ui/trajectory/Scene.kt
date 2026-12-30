package com.sensorlab.android.ui.trajectory

import com.sensorlab.android.sensor.imu.Vec3
import java.io.*
import java.util.zip.CRC32
import kotlin.math.*

internal data class Edge(val a: Int, val b: Int, val delta: Vec3)
internal data class Sample(val node: Int, val point: Vec3)
internal data class Scene(val path: List<Vec3>, val keys: List<Place>, val points: List<Sample>, val loops: List<Edge>) {
    fun encode(): ByteArray {
        require(path.size in 1..500 && keys.size in 1..100)
        val bytes = ByteArrayOutputStream()
        with(DataOutputStream(bytes)) {
            fun xyz(p: Vec3) { writeDouble(p.x); writeDouble(p.y); writeDouble(p.z) }
            writeUTF("SLMAP1")
            writeInt(path.size)
            path.forEach(::xyz)
            writeInt(keys.size)
            for (k in keys) {
                writeInt(k.index); xyz(k.location); xyz(k.direction); writeDouble(k.travel)
                writeInt(k.marks.size)
                for (m in k.marks) { writeLong(m.bits); xyz(m.offset) }
            }
            writeInt(points.size)
            for (p in points) { writeInt(p.node); xyz(p.point) }
            writeInt(loops.size)
            for (e in loops) { writeInt(e.a); writeInt(e.b); xyz(e.delta) }
            writeLong(CRC32().apply { update(bytes.toByteArray()) }.value)
        }
        return bytes.toByteArray()
    }

    fun ply(out: Writer) {
        out.write("ply\nformat ascii 1.0\nelement vertex ${points.size}\nproperty float x\nproperty float y\nproperty float z\nend_header\n")
        for ((_,p) in points) out.write("${p.x} ${p.y} ${p.z}\n")
    }

    companion object {
        fun decode(bytes: ByteArray): Scene = with(DataInputStream(bytes.inputStream())) {
            require(bytes.size in 16..1000000 && readUTF()=="SLMAP1")
            fun count(limit: Int) = readInt().also { require(it in 0..limit) }
            fun xyz() = Vec3(readDouble(),readDouble(),readDouble()).also { require(it.norm() < 10000) }
            val path = List(count(500)) { xyz() }
            require(path.isNotEmpty())
            val keys = List(count(100)) {
                val i = count(path.lastIndex)
                val p = xyz()
                val d = xyz().also { require(it.norm() in .99..1.01) }
                val travel = readDouble().also { require(it.isFinite() && it>=0) }
                val marks = List(count(96)) { Mark(readLong(),xyz()) }
                require(marks.size>=7)
                Place(p,d,marks,travel,i)
            }
            require(keys.isNotEmpty())
            val points = List(count(8000)) { Sample(count(path.lastIndex),xyz()) }
            val loops = List(count(100)) { Edge(count(path.lastIndex),count(path.lastIndex),xyz()) }
            require(available()==8 && readLong()==CRC32().apply { update(bytes,0,bytes.size-8) }.value)
            Scene(path,keys,points,loops)
        }
    }
}

internal fun Vec3.yaw(a: Double) = Vec3(x*cos(a)-y*sin(a),x*sin(a)+y*cos(a),z)

// Translation graph, fixed first node. Keep consecutive odometry measurements and
// relax the residuals of all accepted revisits together.
internal fun optimize(path: List<Vec3>, loops: List<Edge>): List<Vec3> {
    val nodes = path.toMutableList()
    val chain = (1..path.lastIndex).map { Edge(it-1,it,path[it]-path[it-1]) }
    val edges = chain + loops
    repeat(60) {
        for ((a,b,d) in edges) {
            val error = nodes[b]-nodes[a]-d
            if (a!=0) nodes[a] += error*.45
            if (b!=0) nodes[b] -= error*.45
        }
    }
    return nodes
}

internal fun route(path: List<Vec3>, loops: List<Edge>, start: Int, end: Int): List<Int> {
    require(start in path.indices && end in path.indices)
    val distances = DoubleArray(path.size) { Double.POSITIVE_INFINITY }
    val parent = IntArray(path.size) { -1 }
    val done = BooleanArray(path.size)
    distances[start] = 0.0
    while (!done[end]) {
        val i = path.indices.filterNot { done[it] }.minBy { distances[it] }
        done[i] = true
        val neighbors = mutableListOf(i-1,i+1)
        for (link in loops) {
            if (link.a==i) neighbors.add(link.b)
            if (link.b==i) neighbors.add(link.a)
        }
        for (j in neighbors) if (j in path.indices && !done[j]) {
            val next = distances[i]+(path[i]-path[j]).norm()
            if (next < distances[j]) { distances[j]=next; parent[j]=i }
        }
    }
    return generateSequence(end) { parent[it].takeIf { p -> p>=0 } }.toList().asReversed()
}
