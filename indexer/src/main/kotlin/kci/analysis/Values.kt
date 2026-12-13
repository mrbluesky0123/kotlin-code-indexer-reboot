package kci.analysis

import kci.scan.ClassRepo
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InsnNode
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
    private fun staticConst(owner: String, name: String): Any? {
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
