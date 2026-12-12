package dev.comfyfluffy.caustica.compat;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

final class VerifyMixinContractsTest {
    private static final String TARGET_NAME = "example/Target";
    private static final String MIXIN_NAME = "example/TargetMixin";
    private static final String MIXIN_ANN = "Lorg/spongepowered/asm/mixin/Mixin;";
    private static final String INJECT_ANN = "Lorg/spongepowered/asm/mixin/injection/Inject;";
    private static final String MODIFY_ARG_ANN = "Lorg/spongepowered/asm/mixin/injection/ModifyArg;";
    private static final String MODIFY_EXPR_ANN = "Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;";
    private static final String WRAP_OP_ANN = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
    private static final String REDIRECT_ANN = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
    private static final String AT_ANN = "Lorg/spongepowered/asm/mixin/injection/At;";
    private static final String CI = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
    private static final String CIR = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;";
    private static final String OP = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";

    @Test
    void injectValidatesReturnTypeAndCallbackVariant() throws IOException {
        ClassNode target = targetClass();
        MethodNode voidTarget = method(Opcodes.ACC_PUBLIC, "voidWork", "(I)V");
        MethodNode intTarget = method(Opcodes.ACC_PUBLIC, "intWork", "(I)I");
        target.methods.addAll(List.of(voidTarget, intTarget));

        ClassNode badCallback = mixinClass();
        MethodNode h1 = method(Opcodes.ACC_PRIVATE, "wrongVoidCallback", "(I" + CIR + ")V");
        h1.invisibleAnnotations = List.of(annotation(INJECT_ANN, "method", List.of("voidWork"), "at", List.of(at("HEAD"))));
        MethodNode h2 = method(Opcodes.ACC_PRIVATE, "wrongNonVoidCallback", "(I" + CI + ")V");
        h2.invisibleAnnotations = List.of(annotation(INJECT_ANN, "method", List.of("intWork"), "at", List.of(at("HEAD"))));
        MethodNode h3 = method(Opcodes.ACC_PRIVATE, "nonVoidReturn", "(I" + CI + ")I");
        h3.invisibleAnnotations = List.of(annotation(INJECT_ANN, "method", List.of("voidWork"), "at", List.of(at("HEAD"))));
        badCallback.methods.addAll(List.of(h1, h2, h3));

        List<String> errors = VerifyMixinContracts.auditInMemory(badCallback, Map.of(TARGET_NAME, target));
        assertEquals(3, errors.size(), () -> "Expected 3 errors, got " + errors);

        ClassNode good = mixinClass();
        MethodNode g1 = method(Opcodes.ACC_PRIVATE, "goodVoid", "(I" + CI + ")V");
        g1.invisibleAnnotations = List.of(annotation(INJECT_ANN, "method", List.of("voidWork"), "at", List.of(at("HEAD"))));
        MethodNode g2 = method(Opcodes.ACC_PRIVATE, "goodNonVoid", "(I" + CIR + ")V");
        g2.invisibleAnnotations = List.of(annotation(INJECT_ANN, "method", List.of("intWork"), "at", List.of(at("HEAD"))));
        good.methods.addAll(List.of(g1, g2));

        assertEquals(List.of(), VerifyMixinContracts.auditInMemory(good, Map.of(TARGET_NAME, target)));
    }

    @Test
    void fieldAtRespectsOpcodeFilter() throws IOException {
        ClassNode target = targetClass();
        target.fields.add(new FieldNode(Opcodes.ACC_PRIVATE, "value", "I", null, null));
        MethodNode writer = method(Opcodes.ACC_PUBLIC, "writeOnly", "(I)V");
        writer.instructions.add(new FieldInsnNode(Opcodes.PUTFIELD, TARGET_NAME, "value", "I"));
        target.methods.add(writer);

        AnnotationNode getFieldAt = annotation(AT_ANN, "value", "FIELD",
                "target", "L" + TARGET_NAME + ";value:I", "opcode", Opcodes.GETFIELD);
        ClassNode bad = mixinClass();
        MethodNode h = method(Opcodes.ACC_PRIVATE, "onRead", "(" + CI + ")V");
        h.invisibleAnnotations = List.of(annotation(INJECT_ANN, "method", List.of("writeOnly"), "at", List.of(getFieldAt)));
        bad.methods.add(h);

        List<String> errors = VerifyMixinContracts.auditInMemory(bad, Map.of(TARGET_NAME, target));
        assertEquals(1, errors.size(), () -> "Expected missing GETFIELD opcode error, got " + errors);

        writer.instructions.add(new FieldInsnNode(Opcodes.GETFIELD, TARGET_NAME, "value", "I"));
        assertEquals(List.of(), VerifyMixinContracts.auditInMemory(bad, Map.of(TARGET_NAME, target)));
    }

    @Test
    void modifierInjectorsEnforceStaticTargetAndParameterTypes() throws IOException {
        ClassNode target = targetClass();
        MethodNode staticTarget = method(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "runStatic", "()V");
        staticTarget.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "example/Callee", "take", "(ILjava/lang/String;)Z", false));
        staticTarget.instructions.add(new MethodInsnNode(Opcodes.INVOKEVIRTUAL, "example/Helper", "check", "(I)Z", false));
        target.methods.add(staticTarget);

        AnnotationNode invokeTake = annotation(AT_ANN, "value", "INVOKE", "target", "Lexample/Callee;take(ILjava/lang/String;)Z");
        AnnotationNode invokeCheck = annotation(AT_ANN, "value", "INVOKE", "target", "Lexample/Helper;check(I)Z");

        ClassNode bad = mixinClass();
        MethodNode badModifyArg = method(Opcodes.ACC_PRIVATE, "nonStaticBadIndex", "(I)I");
        badModifyArg.invisibleAnnotations = List.of(annotation(MODIFY_ARG_ANN, "method", List.of("runStatic"), "at", invokeTake, "index", 1));
        MethodNode badExpr = method(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "badExprType", "(I)I");
        badExpr.invisibleAnnotations = List.of(annotation(MODIFY_EXPR_ANN, "method", List.of("runStatic"), "at", List.of(invokeTake)));
        MethodNode badWrap = method(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "badWrapArgs", "(Lexample/Helper;Ljava/lang/String;" + OP + ")Z");
        badWrap.invisibleAnnotations = List.of(annotation(WRAP_OP_ANN, "method", List.of("runStatic"), "at", List.of(invokeCheck)));
        MethodNode badRedirect = method(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "badRedirectArgs", "(II)Z");
        badRedirect.invisibleAnnotations = List.of(annotation(REDIRECT_ANN, "method", List.of("runStatic"), "at", invokeTake));
        bad.methods.addAll(List.of(badModifyArg, badExpr, badWrap, badRedirect));

        List<String> errors = VerifyMixinContracts.auditInMemory(bad, Map.of(TARGET_NAME, target));
        assertEquals(5, errors.size(), () -> "Expected 5 errors, got " + errors);

        ClassNode good = mixinClass();
        MethodNode goodModifyArg = method(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "okModifyArg", "(Ljava/lang/String;)Ljava/lang/String;");
        goodModifyArg.invisibleAnnotations = List.of(annotation(MODIFY_ARG_ANN, "method", List.of("runStatic"), "at", invokeTake, "index", 1));
        MethodNode goodExpr = method(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "okExpr", "(Z)Z");
        goodExpr.invisibleAnnotations = List.of(annotation(MODIFY_EXPR_ANN, "method", List.of("runStatic"), "at", List.of(invokeTake)));
        MethodNode goodWrap = method(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "okWrap", "(Lexample/Helper;I" + OP + ")Z");
        goodWrap.invisibleAnnotations = List.of(annotation(WRAP_OP_ANN, "method", List.of("runStatic"), "at", List.of(invokeCheck)));
        MethodNode goodRedirect = method(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC, "okRedirect", "(ILjava/lang/String;)Z");
        goodRedirect.invisibleAnnotations = List.of(annotation(REDIRECT_ANN, "method", List.of("runStatic"), "at", invokeTake));
        good.methods.addAll(List.of(goodModifyArg, goodExpr, goodWrap, goodRedirect));

        assertEquals(List.of(), VerifyMixinContracts.auditInMemory(good, Map.of(TARGET_NAME, target)));
    }

    private static ClassNode targetClass() {
        ClassNode node = new ClassNode();
        node.name = TARGET_NAME;
        node.superName = "java/lang/Object";
        return node;
    }

    private static ClassNode mixinClass() {
        ClassNode node = new ClassNode();
        node.name = MIXIN_NAME;
        node.superName = "java/lang/Object";
        node.invisibleAnnotations = List.of(annotation(MIXIN_ANN, "value", List.of(Type.getObjectType(TARGET_NAME))));
        return node;
    }

    private static MethodNode method(int access, String name, String desc) {
        return new MethodNode(access, name, desc, null, null);
    }

    private static AnnotationNode at(String value) {
        return annotation(AT_ANN, "value", value);
    }

    private static AnnotationNode annotation(String desc, Object... keyValues) {
        AnnotationNode node = new AnnotationNode(desc);
        node.values = new ArrayList<>(List.of(keyValues));
        return node;
    }
}
