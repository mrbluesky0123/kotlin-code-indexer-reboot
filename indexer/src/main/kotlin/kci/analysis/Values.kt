package kci.analysis

import kci.scan.ClassRepo
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode
import org.objectweb.asm.tree.VarInsnNode
import org.objectweb.asm.tree.analysis.Analyzer
import org.objectweb.asm.tree.analysis.Frame
import org.objectweb.asm.tree.analysis.SourceInterpreter
import org.objectweb.asm.tree.analysis.SourceValue

/** 호출 인자의 "출처". 실행 없이 바이트코드 데이터 흐름만으로 알아낸다. */
sealed interface V {
    data class Const(val value: Any) : V                              // 문자열/숫자 리터럴 (const val 포함: 컴파일 시 인라인됨)
    data class EnumConst(val owner: String, val name: String) : V     // ErrorCode.X
    data class NewObj(val type: String, val insn: AbstractInsnNode) : V  // new X(...)
    data class Param(val index: Int, val type: Type) : V              // 함수 파라미터 (this 제외 0부터)
    data class FieldRef(val owner: String, val name: String, val desc: String) : V
    data class Ret(val owner: String, val name: String, val desc: String) : V  // 다른 함수의 반환값
    data class ClassLit(val type: String) : V
    data object Unknown : V
}

/**
 * 문자열(URL 경로 등)을 조각으로 복원한 것. "/points/" + userId + "/use" → [Lit("/points/"), Var, Lit("/use")]
 * Param 은 래퍼 함수 요약용(호출자 쪽에서 채움), Field 는 @Value 설정값일 수 있어 Indexer 가 해석한다.
 */
sealed interface Part {
    data class Lit(val s: String) : Part
    data class P(val index: Int) : Part
    data class Field(val owner: String, val name: String) : Part
    data object Var : Part
}

/** 메서드 하나에 대한 데이터 흐름 분석 결과. */
class MethodFlow(val owner: String, val method: MethodNode, private val repo: ClassRepo) {
    private val frames: Array<Frame<SourceValue>?>? = try {
        Analyzer(SourceInterpreter()).analyze(owner, method)
    } catch (e: Exception) {
        null // 분석 불가 메서드: 호출 목록만 쓰고 값 추적은 포기
    }
    val analyzable get() = frames != null

    private val isStatic = method.access and Opcodes.ACC_STATIC != 0
    private val argTypes = Type.getArgumentTypes(method.desc)

    /** 로컬 슬롯 -> 파라미터 인덱스 (this 제외) */
    private val slotToParam: Map<Int, Int> = buildMap {
        var slot = if (isStatic) 0 else 1
        argTypes.forEachIndexed { i, t -> put(slot, i); slot += t.size }
    }

    fun frame(insn: AbstractInsnNode): Frame<SourceValue>? = frames?.getOrNull(method.instructions.indexOf(insn))

    /** 호출 명령어 직전 스택에서 인자 n 개(리시버 제외)의 출처. */
    fun args(insn: MethodInsnNode): List<Set<V>> {
        val f = frame(insn) ?: return Type.getArgumentTypes(insn.desc).map { setOf(V.Unknown) }
        val n = Type.getArgumentTypes(insn.desc).size
        val top = f.stackSize
        return (0 until n).map { i -> resolve(f.getStack(top - n + i)) }
    }

    /** 생성자 호출(invokespecial <init>)에서 대응되는 NEW 명령어. new X; dup; ...; invokespecial X.<init> 패턴. */
    fun newInsnOf(ctorCall: MethodInsnNode): AbstractInsnNode? {
        val f = frame(ctorCall) ?: return null
        val n = Type.getArgumentTypes(ctorCall.desc).size
        val receiver = f.getStack(f.stackSize - n - 1)
        for (p in receiver.insns) {
            if (p is TypeInsnNode && p.opcode == Opcodes.NEW) return p
            if (p is InsnNode && p.opcode == Opcodes.DUP) {
                var prev = p.previous
                while (prev != null && prev.opcode < 0) prev = prev.previous
                if (prev is TypeInsnNode && prev.opcode == Opcodes.NEW) return prev
            }
        }
        return null
    }

    /** 호출 명령어 직전 스택에서 인자 i (리시버 제외) 의 SourceValue. */
    fun argValue(insn: AbstractInsnNode, i: Int, n: Int): SourceValue? {
        val f = frame(insn) ?: return null
        return f.getStack(f.stackSize - n + i)
    }

    /** 인스턴스 호출의 리시버 SourceValue. */
    fun receiverValue(insn: MethodInsnNode): SourceValue? {
        val f = frame(insn) ?: return null
        val n = Type.getArgumentTypes(insn.desc).size
        return f.getStack(f.stackSize - n - 1).takeIf { f.stackSize - n - 1 >= 0 }
    }

    /**
     * 값을 "만든" 명령어. 로컬 저장/로드, DUP, CHECKCAST 를 걷어낸다.
     * 파라미터에서 온 값이면 그 파라미터를 읽는 VarInsnNode(로컬이 비어 있음)를 돌려준다 → [paramIndexOf] 로 확인.
     */
    fun origin(sv: SourceValue?, depth: Int = 0): AbstractInsnNode? {
        val insn = sv?.insns?.firstOrNull() ?: return null
        if (depth > 12) return null
        return when {
            insn is VarInsnNode && insn.opcode in Opcodes.ISTORE..Opcodes.ASTORE -> origin(frame(insn)?.let { it.getStack(it.stackSize - 1) }, depth + 1)
            insn is VarInsnNode -> {
                val local = frame(insn)?.getLocal(insn.`var`)
                if (local == null || local.insns.isEmpty()) insn else origin(local, depth + 1)
            }
            insn is InsnNode && insn.opcode in Opcodes.DUP..Opcodes.DUP_X2 -> origin(frame(insn)?.let { it.getStack(it.stackSize - 1) }, depth + 1)
            insn is TypeInsnNode && insn.opcode == Opcodes.CHECKCAST -> origin(frame(insn)?.let { it.getStack(it.stackSize - 1) }, depth + 1)
            else -> insn
        }
    }

    fun paramIndexOf(insn: AbstractInsnNode?): Int? = (insn as? VarInsnNode)?.let { v ->
        if (v.opcode in Opcodes.ILOAD..Opcodes.ALOAD && frame(v)?.getLocal(v.`var`)?.insns.isNullOrEmpty()) slotToParam[v.`var`] else null
    }

    /** 문자열 값을 조각으로 복원. 상수, 문자열 템플릿(invokedynamic concat / StringBuilder), 파라미터, 필드. */
    fun template(sv: SourceValue?, depth: Int = 0): List<Part> {
        if (depth > 16) return listOf(Part.Var)
        val o = origin(sv, depth) ?: return listOf(Part.Var)
        paramIndexOf(o)?.let { return listOf(Part.P(it)) }
        return when (o) {
            is LdcInsnNode -> if (o.cst is String) listOf(Part.Lit(o.cst as String)) else listOf(Part.Var)
            is FieldInsnNode -> when {
                o.opcode == Opcodes.GETSTATIC -> staticConst(o.owner, o.name)?.let { listOf(Part.Lit(it.toString())) } ?: listOf(Part.Field(o.owner, o.name))
                o.opcode == Opcodes.GETFIELD -> listOf(Part.Field(o.owner, o.name))
                else -> listOf(Part.Var)
            }
            is InvokeDynamicInsnNode -> if (o.name == "makeConcatWithConstants") {
                val recipe = o.bsmArgs.firstOrNull() as? String ?: return listOf(Part.Var)
                val n = Type.getArgumentTypes(o.desc).size
                var argI = 0; var constI = 1
                val out = mutableListOf<Part>()
                for (ch in recipe) when (ch) {
                    '\u0001' -> { out += template(argValue(o, argI, n), depth + 1); argI++ }
                    '\u0002' -> { out += Part.Lit(o.bsmArgs.getOrNull(constI)?.toString() ?: ""); constI++ }
                    else -> out += Part.Lit(ch.toString())
                }
                out
            } else listOf(Part.Var)
            is MethodInsnNode -> when {
                o.owner == "java/lang/StringBuilder" && o.name == "toString" -> template(receiverValue(o), depth + 1)
                o.owner == "java/lang/StringBuilder" && o.name == "append" && Type.getArgumentTypes(o.desc).size == 1 ->
                    template(receiverValue(o), depth + 1) + template(argValue(o, 0, 1), depth + 1)
                else -> listOf(Part.Var)
            }
            is TypeInsnNode -> if (o.opcode == Opcodes.NEW && o.desc == "java/lang/StringBuilder") {
                // new StringBuilder(초기값) 이면 그 값, 아니면 빈 문자열
                var p = o.next
                while (p != null && !(p is MethodInsnNode && p.owner == "java/lang/StringBuilder" && p.name == "<init>")) p = p.next
                if (p is MethodInsnNode && p.desc == "(Ljava/lang/String;)V") template(argValue(p, 0, 1), depth + 1) else emptyList()
            } else listOf(Part.Var)
            else -> listOf(Part.Var)
        }
    }

    /**
     * 문자열 목록 인자 복원: "a" / arrayOf("a","b") (vararg 포함) / listOf(...) / setOf(...) / List.of / Arrays.asList.
     * 원소 중 하나라도 리터럴로 못 풀면 null.
     */
    fun strings(sv: SourceValue?, depth: Int = 0): List<String>? {
        if (depth > 6) return null
        val o = origin(sv) ?: return null
        fun lit(v: SourceValue?): String? = template(v).let { ps -> if (ps.all { it is Part.Lit }) ps.joinToString("") { (it as Part.Lit).s } else null }
        return when {
            o is TypeInsnNode && o.opcode == Opcodes.ANEWARRAY -> {
                val out = mutableListOf<String>()
                for (i in method.instructions) {
                    if (i.opcode != Opcodes.AASTORE) continue
                    val f = frame(i) ?: continue
                    if (origin(f.getStack(f.stackSize - 3)) !== o) continue
                    out += lit(f.getStack(f.stackSize - 1)) ?: return null
                }
                out
            }
            o is MethodInsnNode && o.name in setOf("listOf", "setOf", "mutableListOf", "arrayListOf", "mutableSetOf", "arrayOf", "of", "asList") &&
                o.owner in setOf("kotlin/collections/CollectionsKt", "kotlin/collections/SetsKt", "kotlin/collections/ArraysKt", "java/util/List", "java/util/Set", "java/util/Arrays") -> {
                val n = Type.getArgumentTypes(o.desc).size
                when {
                    n == 0 -> emptyList()
                    n == 1 && Type.getArgumentTypes(o.desc)[0].sort == Type.ARRAY -> strings(argValue(o, 0, 1), depth + 1)
                    else -> (0 until n).map { lit(argValue(o, it, n)) ?: return null }
                }
            }
            else -> lit(sv)?.let { listOf(it) }
        }
    }

    fun resolve(sv: SourceValue, depth: Int = 0, seen: MutableSet<AbstractInsnNode> = HashSet()): Set<V> {
        if (sv.insns.isEmpty()) return setOf(V.Unknown)
        val out = LinkedHashSet<V>()
        for (insn in sv.insns) out += resolveInsn(insn, depth, seen)
        return out
    }

    private fun resolveInsn(insn: AbstractInsnNode, depth: Int, seen: MutableSet<AbstractInsnNode>): Set<V> {
        if (depth > 12 || !seen.add(insn)) return setOf(V.Unknown)
        return when (insn) {
            is LdcInsnNode -> when (val c = insn.cst) {
                is Type -> setOf(V.ClassLit(c.internalName))
                else -> setOf(V.Const(c))
            }
            is FieldInsnNode -> when (insn.opcode) {
                Opcodes.GETSTATIC ->
                    if (insn.desc == "L${insn.owner};" && repo.isEnum(insn.owner)) setOf(V.EnumConst(insn.owner, insn.name))
                    else staticConst(insn.owner, insn.name)?.let { setOf(V.Const(it)) } ?: setOf(V.FieldRef(insn.owner, insn.name, insn.desc))
                Opcodes.GETFIELD -> setOf(V.FieldRef(insn.owner, insn.name, insn.desc))
                else -> setOf(V.Unknown)
            }
            is TypeInsnNode -> when (insn.opcode) {
                Opcodes.NEW -> setOf(V.NewObj(insn.desc, insn))
                Opcodes.CHECKCAST -> frame(insn)?.let { f -> resolve(f.getStack(f.stackSize - 1), depth + 1, seen) } ?: setOf(V.Unknown)
                else -> setOf(V.Unknown)
            }
            is VarInsnNode -> {
                if (insn.opcode in Opcodes.ISTORE..Opcodes.ASTORE) {
                    // 저장되는 값의 출처
                    frame(insn)?.let { f -> resolve(f.getStack(f.stackSize - 1), depth + 1, seen) } ?: setOf(V.Unknown)
                } else {
                    val local = frame(insn)?.getLocal(insn.`var`) ?: return setOf(V.Unknown)
                    if (local.insns.isEmpty()) {
                        slotToParam[insn.`var`]?.let { setOf(V.Param(it, argTypes[it])) } ?: setOf(V.Unknown)
                    } else resolve(local, depth + 1, seen)
                }
            }
            is InsnNode -> when (insn.opcode) {
                Opcodes.DUP, Opcodes.DUP_X1, Opcodes.DUP_X2 ->
                    frame(insn)?.let { f -> resolve(f.getStack(f.stackSize - 1), depth + 1, seen) } ?: setOf(V.Unknown)
                in Opcodes.ICONST_M1..Opcodes.ICONST_5 -> setOf(V.Const(insn.opcode - Opcodes.ICONST_0))
                Opcodes.LCONST_0, Opcodes.LCONST_1 -> setOf(V.Const((insn.opcode - Opcodes.LCONST_0).toLong()))
                else -> setOf(V.Unknown)
            }
            // -3, 100, 1000 같은 정수 리터럴 (bipush/sipush). 오류코드 enum 의 code: Int 필드가 여기로 온다
            is org.objectweb.asm.tree.IntInsnNode ->
                if (insn.opcode == Opcodes.BIPUSH || insn.opcode == Opcodes.SIPUSH) setOf(V.Const(insn.operand)) else setOf(V.Unknown)
            is MethodInsnNode -> {
                // 박싱(Long.valueOf 등)과 String.valueOf 는 인자를 그대로 따라간다
                if ((insn.name == "valueOf" && insn.owner.startsWith("java/lang/")) || insn.owner == "kotlin/coroutines/jvm/internal/Boxing") {
                    val f = frame(insn)
                    if (f != null && Type.getArgumentTypes(insn.desc).size == 1) return resolve(f.getStack(f.stackSize - 1), depth + 1, seen)
                }
                setOf(V.Ret(insn.owner, insn.name, insn.desc))
            }
            else -> setOf(V.Unknown)
        }
    }

    /** static final 상수 (ConstantValue 속성 또는 <clinit> 에서 ldc 로 초기화된 필드). */
    fun staticConst(owner: String, name: String): Any? {
        val c = repo.classes[owner] ?: return null
        c.node.fields.firstOrNull { it.name == name }?.value?.let { return it }
        val clinit = c.node.methods.firstOrNull { it.name == "<clinit>" } ?: return null
        for (i in clinit.instructions) {
            if (i is FieldInsnNode && i.opcode == Opcodes.PUTSTATIC && i.owner == owner && i.name == name) {
                var p = i.previous
                while (p != null && p.opcode < 0) p = p.previous
                if (p is LdcInsnNode && p.cst !is Type) return p.cst
                return null
            }
        }
        return null
    }
}

/** V 로부터 "구체적인 타입" 추정 (메시지 타입, 이벤트 타입 판정용). */
fun V.typeName(): String? = when (this) {
    is V.NewObj -> type
    is V.Ret -> Type.getReturnType(desc).takeIf { it.sort == Type.OBJECT }?.internalName
    is V.FieldRef -> Type.getType(desc).takeIf { it.sort == Type.OBJECT }?.internalName
    is V.Param -> type.takeIf { it.sort == Type.OBJECT }?.internalName
    else -> null
}?.takeIf { it != "java/lang/Object" }
