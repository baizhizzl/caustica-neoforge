package dev.comfyfluffy.caustica.compat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/** Static ABI audit without initializing Minecraft, SDL or Vulkan; not a substitute for a client smoke test. */
public final class VerifyMixinContracts {
    private static final String MIXIN = "Lorg/spongepowered/asm/mixin/Mixin;";
    private static final String SHADOW = "Lorg/spongepowered/asm/mixin/Shadow;";
    private static final String ACCESSOR = "Lorg/spongepowered/asm/mixin/gen/Accessor;";
    private static final String INVOKER = "Lorg/spongepowered/asm/mixin/gen/Invoker;";
    private static final String INJECT = "Lorg/spongepowered/asm/mixin/injection/Inject;";
    private static final String REDIRECT = "Lorg/spongepowered/asm/mixin/injection/Redirect;";
    private static final String MODIFY_ARG = "Lorg/spongepowered/asm/mixin/injection/ModifyArg;";
    private static final String MODIFY_ARGS = "Lorg/spongepowered/asm/mixin/injection/ModifyArgs;";
    private static final String WRAP_OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/WrapOperation;";
    private static final String WRAP_METHOD = "Lcom/llamalad7/mixinextras/injector/wrapmethod/WrapMethod;";
    private static final String MODIFY_EXPR = "Lcom/llamalad7/mixinextras/injector/ModifyExpressionValue;";
    private static final String CALLBACK_INFO = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfo;";
    private static final String CALLBACK_INFO_RETURNABLE = "Lorg/spongepowered/asm/mixin/injection/callback/CallbackInfoReturnable;";
    private static final String OPERATION = "Lcom/llamalad7/mixinextras/injector/wrapoperation/Operation;";
    private static final Map<String, ClassNode> CLASSES = new HashMap<>();
    private static final List<String> ERRORS = new ArrayList<>();
    private static int checks;

    private VerifyMixinContracts() {}

    public static void main(String[] args) throws IOException {
        CLASSES.clear();
        ERRORS.clear();
        checks = 0;
        String json = Files.readString(Path.of(args[0]));
        require(!Pattern.compile("\"mixins\"\\s*:").matcher(json).find(),
                "Client-only mod must not declare common \"mixins\" in caustica.mixins.json");
        require(!Pattern.compile("\"server\"\\s*:").matcher(json).find(),
                "Client-only mod must not declare \"server\" mixins in caustica.mixins.json");
        var packageMatch = Pattern.compile("\"package\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        if (!packageMatch.find()) {
            throw new IllegalArgumentException("Missing mixin package");
        }
        String prefix = packageMatch.group(1).replace('.', '/') + "/";
        var clientMatch = Pattern.compile("\"client\"\\s*:\\s*\\[([^\\]]*)]", Pattern.DOTALL).matcher(json);
        if (!clientMatch.find()) {
            throw new IllegalArgumentException("Missing client mixins");
        }
        var names = Pattern.compile("\"([^\"]+)\"").matcher(clientMatch.group(1));
        int count = 0;
        while (names.find()) {
            audit(prefix + names.group(1));
            count++;
        }
        if (!ERRORS.isEmpty()) {
            ERRORS.forEach(System.err::println);
            throw new IllegalStateException(ERRORS.size() + " mixin contract violations");
        }
        System.out.println("Verified " + checks + " bytecode contracts across " + count + " client mixins.");
    }

    static List<String> auditInMemory(ClassNode mixin, Map<String, ClassNode> classes) throws IOException {
        CLASSES.clear();
        CLASSES.putAll(classes);
        CLASSES.put(mixin.name, mixin);
        ERRORS.clear();
        checks = 0;
        try {
            audit(mixin.name);
            return List.copyOf(ERRORS);
        } finally {
            CLASSES.clear();
            ERRORS.clear();
            checks = 0;
        }
    }

    private static void audit(String name) throws IOException {
        ClassNode mixin = read(name);
        AnnotationNode mixinAnnotation = annotation(mixin.visibleAnnotations, mixin.invisibleAnnotations, MIXIN);
        List<Type> targets = new ArrayList<>(value(mixinAnnotation, "value", List.of()));
        List<String> namedTargets = value(mixinAnnotation, "targets", List.of());
        for (String namedTarget : namedTargets) {
            targets.add(Type.getObjectType(namedTarget.replace('.', '/')));
        }
        require(!targets.isEmpty(), name + ": no class targets");
        for (Type targetType : targets) {
            ClassNode target = read(targetType.getInternalName());
            for (FieldNode field : mixin.fields) {
                if (annotation(field.visibleAnnotations, field.invisibleAnnotations, SHADOW) != null) {
                    require(findField(target, field.name, field.desc) != null,
                            name + ": missing shadow field " + field.name + field.desc + " on " + target.name);
                }
            }
            for (MethodNode handler : mixin.methods) {
                String context = name + "#" + handler.name;
                if (annotation(handler.visibleAnnotations, handler.invisibleAnnotations, SHADOW) != null) {
                    require(!findMethods(target, handler.name + handler.desc, true).isEmpty(), context + ": missing shadow method");
                }
                AnnotationNode accessor = annotation(handler.visibleAnnotations, handler.invisibleAnnotations, ACCESSOR);
                if (accessor != null) {
                    String fieldName = value(accessor, "value", "");
                    if (fieldName.isEmpty()) {
                        fieldName = inferAccessorTarget(handler.name);
                    }
                    Type[] arguments = Type.getArgumentTypes(handler.desc);
                    String fieldType = arguments.length == 0 ? Type.getReturnType(handler.desc).getDescriptor()
                            : arguments[0].getDescriptor();
                    require(findField(target, fieldName, fieldType) != null, context + ": missing accessor field " + fieldName + fieldType);
                }
                AnnotationNode invoker = annotation(handler.visibleAnnotations, handler.invisibleAnnotations, INVOKER);
                if (invoker != null) {
                    String methodName = value(invoker, "value", "");
                    if (methodName.isEmpty()) {
                        methodName = inferInvokerTarget(handler.name);
                    }
                    require(!findMethods(target, methodName + handler.desc, true).isEmpty(),
                            context + ": missing invoker method " + methodName + handler.desc + " on " + target.name);
                }
                for (AnnotationNode injection : annotations(handler.visibleAnnotations, handler.invisibleAnnotations)) {
                    Object methodValue = value(injection, "method", null);
                    if (methodValue == null) {
                        continue;
                    }
                    List<String> selectors = methodValue instanceof List<?> list
                            ? list.stream().map(String.class::cast).toList() : List.of((String) methodValue);
                    for (String selector : selectors) {
                        List<MethodNode> methods = findMethods(target, selector, false);
                        require(!methods.isEmpty(), context + ": missing method " + selector + " on " + target.name);
                        for (MethodNode method : methods) {
                            if (injection.desc.equals(INJECT)) {
                                auditCallback(context, handler, method);
                            } else if (injection.desc.equals(WRAP_METHOD)) {
                                auditWrapMethod(context, handler, method);
                            } else if (injection.desc.equals(REDIRECT) || injection.desc.equals(MODIFY_ARG)
                                    || injection.desc.equals(MODIFY_ARGS) || injection.desc.equals(WRAP_OPERATION)
                                    || injection.desc.equals(MODIFY_EXPR)) {
                                auditInjectorModifier(context, injection, handler, method);
                            }
                            for (AnnotationNode at : atNodes(injection)) {
                                auditAt(context, method, at);
                            }
                        }
                    }
                }
            }
        }
    }

    private static void auditCallback(String context, MethodNode handler, MethodNode target) {
        require(Type.getReturnType(handler.desc).equals(Type.VOID_TYPE),
                context + ": @Inject handler must return void");
        Type[] arguments = Type.getArgumentTypes(handler.desc);
        int callback = -1;
        for (int i = 0; i < arguments.length; i++) {
            String desc = arguments[i].getDescriptor();
            if (desc.equals(CALLBACK_INFO) || desc.equals(CALLBACK_INFO_RETURNABLE)) {
                callback = i;
                break;
            }
        }
        require(callback >= 0, context + ": no callback argument");
        if (callback >= 0) {
            String expectedCallback = Type.getReturnType(target.desc).equals(Type.VOID_TYPE)
                    ? CALLBACK_INFO : CALLBACK_INFO_RETURNABLE;
            require(arguments[callback].getDescriptor().equals(expectedCallback),
                    context + ": expected " + expectedCallback + " for " + target.name + target.desc
                            + " but got " + arguments[callback].getDescriptor());
        }
        Type[] targetArguments = Type.getArgumentTypes(target.desc);
        if (callback > 0) {
            require(callback == targetArguments.length, context + ": callback arguments do not match " + target.name + target.desc);
            for (int i = 0; i < Math.min(callback, targetArguments.length); i++) {
                require(arguments[i].equals(targetArguments[i]), context + ": argument " + i + " must be " + targetArguments[i]);
            }
        }
        require((handler.access & Opcodes.ACC_STATIC) == (target.access & Opcodes.ACC_STATIC), context + ": static callback mismatch");
    }

    private static void auditWrapMethod(String context, MethodNode handler, MethodNode target) {
        Type[] arguments = Type.getArgumentTypes(handler.desc);
        Type[] targetArguments = Type.getArgumentTypes(target.desc);
        require(arguments.length == targetArguments.length + 1,
                context + ": @WrapMethod must accept target arguments followed by Operation");
        for (int i = 0; i < Math.min(arguments.length, targetArguments.length); i++) {
            require(arguments[i].equals(targetArguments[i]),
                    context + ": @WrapMethod argument " + i + " must be " + targetArguments[i]);
        }
        require(arguments.length > 0 && arguments[arguments.length - 1].getDescriptor().equals(OPERATION),
                context + ": @WrapMethod final argument must be Operation");
        require(Type.getReturnType(handler.desc).equals(Type.getReturnType(target.desc)),
                context + ": @WrapMethod return type must match target");
        require((handler.access & Opcodes.ACC_STATIC) == (target.access & Opcodes.ACC_STATIC),
                context + ": @WrapMethod static mismatch");
    }

    private static void auditInjectorModifier(
            String context,
            AnnotationNode injection,
            MethodNode handler,
            MethodNode target
    ) {
        if ((target.access & Opcodes.ACC_STATIC) != 0) {
            require((handler.access & Opcodes.ACC_STATIC) != 0,
                    context + ": injector into static target method must be static");
        }
        Type returnType = Type.getReturnType(handler.desc);
        Type[] args = Type.getArgumentTypes(handler.desc);
        List<AnnotationNode> ats = atNodes(injection);
        if (injection.desc.equals(MODIFY_ARG)) {
            require(args.length >= 1, context + ": @ModifyArg handler must accept the modified argument");
            require(!returnType.equals(Type.VOID_TYPE), context + ": @ModifyArg handler must return modified value");
            if (args.length == 1) {
                require(args[0].equals(returnType),
                        context + ": @ModifyArg single argument " + args[0] + " must match return " + returnType);
            }
            int index = value(injection, "index", -1);
            for (AnnotationNode at : ats) {
                String kind = value(at, "value", "");
                if (!("INVOKE".equals(kind) || "INVOKE_STRING".equals(kind))) {
                    continue;
                }
                Type[] invokedArgs = invokeArgumentTypes(value(at, "target", ""));
                if (invokedArgs == null) {
                    continue;
                }
                if (index >= 0) {
                    require(index < invokedArgs.length && invokedArgs[index].equals(returnType),
                            context + ": @ModifyArg index " + index + " does not match " + returnType);
                } else {
                    boolean found = false;
                    for (Type invokedArg : invokedArgs) {
                        if (invokedArg.equals(returnType)) {
                            found = true;
                            break;
                        }
                    }
                    require(found, context + ": @ModifyArg type " + returnType + " not present in target call");
                }
            }
        } else if (injection.desc.equals(MODIFY_ARGS)) {
            require(returnType.equals(Type.VOID_TYPE), context + ": @ModifyArgs handler must return void");
            require(args.length >= 1 && args[0].getDescriptor().equals("Lorg/spongepowered/asm/mixin/injection/invoke/arg/Args;"),
                    context + ": @ModifyArgs first argument must be Args");
        } else if (injection.desc.equals(MODIFY_EXPR)) {
            require(args.length >= 1 && !returnType.equals(Type.VOID_TYPE) && args[0].equals(returnType),
                    context + ": @ModifyExpressionValue first argument must match non-void return type");
            for (AnnotationNode at : ats) {
                String kind = value(at, "value", "");
                String selector = value(at, "target", "");
                if ("INVOKE".equals(kind) || "INVOKE_STRING".equals(kind)) {
                    Type invokedReturn = invokeReturnType(selector);
                    if (invokedReturn != null) {
                        require(returnType.equals(invokedReturn),
                                context + ": @ModifyExpressionValue type " + returnType + " does not match " + invokedReturn);
                    }
                } else if ("FIELD".equals(kind)) {
                    Type fieldType = fieldDescriptorType(selector);
                    if (fieldType != null) {
                        require(returnType.equals(fieldType),
                                context + ": @ModifyExpressionValue type " + returnType + " does not match field " + fieldType);
                    }
                }
            }
        } else if (injection.desc.equals(WRAP_OPERATION)) {
            int operationIndex = -1;
            for (int i = 0; i < args.length; i++) {
                if (args[i].getDescriptor().equals(OPERATION)) {
                    operationIndex = i;
                    break;
                }
            }
            require(operationIndex >= 0, context + ": @WrapOperation handler must accept Operation");
            for (AnnotationNode at : ats) {
                String kind = value(at, "value", "");
                String selector = value(at, "target", "");
                if (!("INVOKE".equals(kind) || "INVOKE_STRING".equals(kind))) {
                    continue;
                }
                Type invokedReturn = invokeReturnType(selector);
                if (invokedReturn != null) {
                    require(returnType.equals(invokedReturn),
                            context + ": @WrapOperation return " + returnType + " does not match " + invokedReturn);
                }
                MethodInsnNode invoke = findInvokeInsn(target, selector);
                if (invoke != null && operationIndex >= 0) {
                    Type[] invokedArgs = Type.getArgumentTypes(invoke.desc);
                    boolean hasReceiver = invoke.getOpcode() != Opcodes.INVOKESTATIC;
                    int offset = hasReceiver ? 1 : 0;
                    int expectedCount = offset + invokedArgs.length;
                    require(operationIndex == expectedCount,
                            context + ": @WrapOperation expects " + expectedCount + " arguments before Operation, got " + operationIndex);
                    if (operationIndex == expectedCount) {
                        if (hasReceiver) {
                            require(args[0].getSort() == Type.OBJECT || args[0].getSort() == Type.ARRAY,
                                    context + ": @WrapOperation receiver argument must be reference type for " + invoke.owner);
                        }
                        for (int i = 0; i < invokedArgs.length; i++) {
                            require(args[offset + i].equals(invokedArgs[i]),
                                    context + ": @WrapOperation argument " + (offset + i) + " must be " + invokedArgs[i]);
                        }
                    }
                }
            }
        } else if (injection.desc.equals(REDIRECT)) {
            for (AnnotationNode at : ats) {
                String kind = value(at, "value", "");
                String selector = value(at, "target", "");
                if (!("INVOKE".equals(kind) || "INVOKE_STRING".equals(kind))) {
                    continue;
                }
                Type invokedReturn = invokeReturnType(selector);
                if (invokedReturn != null) {
                    require(returnType.equals(invokedReturn),
                            context + ": @Redirect return " + returnType + " does not match " + invokedReturn);
                }
                MethodInsnNode invoke = findInvokeInsn(target, selector);
                if (invoke != null) {
                    Type[] invokedArgs = Type.getArgumentTypes(invoke.desc);
                    boolean hasReceiver = invoke.getOpcode() != Opcodes.INVOKESTATIC;
                    int offset = hasReceiver ? 1 : 0;
                    int requiredPrefix = offset + invokedArgs.length;
                    require(args.length >= requiredPrefix,
                            context + ": @Redirect expects at least " + requiredPrefix + " arguments for " + selector);
                    if (args.length >= requiredPrefix) {
                        if (hasReceiver) {
                            require(args[0].getSort() == Type.OBJECT || args[0].getSort() == Type.ARRAY,
                                    context + ": @Redirect receiver argument must be reference type for " + invoke.owner);
                        }
                        for (int i = 0; i < invokedArgs.length; i++) {
                            require(args[offset + i].equals(invokedArgs[i]),
                                    context + ": @Redirect argument " + (offset + i) + " must be " + invokedArgs[i]);
                        }
                    }
                }
            }
        }
    }

    private static List<AnnotationNode> atNodes(AnnotationNode injection) {
        Object atValue = value(injection, "at", null);
        if (atValue instanceof AnnotationNode at) {
            return List.of(at);
        }
        if (atValue instanceof List<?> ats) {
            List<AnnotationNode> result = new ArrayList<>(ats.size());
            for (Object at : ats) {
                if (at instanceof AnnotationNode node) {
                    result.add(node);
                }
            }
            return result;
        }
        return List.of();
    }

    private static Type invokeReturnType(String selector) {
        int lparen = selector.indexOf('(');
        return lparen > 0 ? Type.getReturnType(selector.substring(lparen)) : null;
    }

    private static Type[] invokeArgumentTypes(String selector) {
        int lparen = selector.indexOf('(');
        return lparen > 0 ? Type.getArgumentTypes(selector.substring(lparen)) : null;
    }

    private static Type fieldDescriptorType(String selector) {
        int colon = selector.indexOf(':');
        return colon > 0 && colon + 1 < selector.length() ? Type.getType(selector.substring(colon + 1)) : null;
    }

    private static MethodInsnNode findInvokeInsn(MethodNode method, String selector) {
        int separator = selector.indexOf(';');
        if (!selector.startsWith("L") || separator <= 0) {
            return null;
        }
        String owner = selector.substring(1, separator);
        String member = selector.substring(separator + 1);
        for (var instruction : method.instructions) {
            if (instruction instanceof MethodInsnNode invoke && invoke.owner.equals(owner)
                    && (invoke.name + invoke.desc).equals(member)) {
                return invoke;
            }
        }
        return null;
    }

    private static String inferAccessorTarget(String methodName) {
        for (String prefix : List.of("get", "set", "is")) {
            if (methodName.startsWith(prefix) && methodName.length() > prefix.length()
                    && Character.isUpperCase(methodName.charAt(prefix.length()))) {
                return Character.toLowerCase(methodName.charAt(prefix.length()))
                        + methodName.substring(prefix.length() + 1);
            }
        }
        return methodName;
    }

    private static String inferInvokerTarget(String methodName) {
        for (String prefix : List.of("call", "invoke")) {
            if (methodName.startsWith(prefix) && methodName.length() > prefix.length()
                    && Character.isUpperCase(methodName.charAt(prefix.length()))) {
                return Character.toLowerCase(methodName.charAt(prefix.length()))
                        + methodName.substring(prefix.length() + 1);
            }
        }
        return methodName;
    }

    private static void auditAt(String context, MethodNode method, AnnotationNode at) {
        String kind = value(at, "value", "");
        String selector = value(at, "target", "");
        boolean isInvoke = kind.equals("INVOKE") || kind.equals("INVOKE_STRING");
        boolean isField = kind.equals("FIELD");
        if (!isInvoke && !isField) {
            return;
        }
        int separator = selector.indexOf(';');
        require(selector.startsWith("L") && separator > 0, context + ": invalid At target " + selector);
        if (!selector.startsWith("L") || separator <= 0) {
            return;
        }
        String owner = selector.substring(1, separator);
        String member = selector.substring(separator + 1);
        int requiredOpcode = isField ? value(at, "opcode", 0) : 0;
        int matches = 0;
        for (var instruction : method.instructions) {
            if (isInvoke && instruction instanceof MethodInsnNode invoke && invoke.owner.equals(owner)
                    && (invoke.name + invoke.desc).equals(member)) {
                matches++;
            } else if (isField && instruction instanceof FieldInsnNode field && field.owner.equals(owner)
                    && (field.name + ":" + field.desc).equals(member)
                    && (requiredOpcode == 0 || field.getOpcode() == requiredOpcode)) {
                matches++;
            }
        }
        int ordinal = value(at, "ordinal", -1);
        require(matches > Math.max(ordinal, 0), context + ": absent injection point " + selector
                + " (ordinal " + ordinal + (requiredOpcode != 0 ? ", opcode " + requiredOpcode : "")
                + ") in " + method.name + method.desc);
    }

    private static List<MethodNode> findMethods(ClassNode target, String selector, boolean includeSuper) throws IOException {
        List<MethodNode> methods = new ArrayList<>();
        for (MethodNode method : target.methods) {
            if (selector.equals(method.name) || selector.equals(method.name + method.desc)) {
                methods.add(method);
            }
        }
        if (includeSuper && methods.isEmpty() && target.superName != null && !target.superName.equals("java/lang/Object")) {
            methods.addAll(findMethods(read(target.superName), selector, true));
        }
        return methods;
    }

    private static FieldNode findField(ClassNode target, String name, String desc) throws IOException {
        for (FieldNode field : target.fields) {
            if (field.name.equals(name) && field.desc.equals(desc)) {
                return field;
            }
        }
        return target.superName != null && !target.superName.equals("java/lang/Object")
                ? findField(read(target.superName), name, desc) : null;
    }

    private static ClassNode read(String name) throws IOException {
        ClassNode cached = CLASSES.get(name);
        if (cached != null) {
            return cached;
        }
        try (var input = VerifyMixinContracts.class.getClassLoader().getResourceAsStream(name + ".class")) {
            if (input == null) {
                throw new IOException("Class unavailable on target classpath: " + name);
            }
            ClassNode node = new ClassNode();
            new ClassReader(input).accept(node, ClassReader.SKIP_FRAMES);
            CLASSES.put(name, node);
            return node;
        }
    }

    private static void require(boolean condition, String error) {
        checks++;
        if (!condition) {
            ERRORS.add(error);
        }
    }

    private static List<AnnotationNode> annotations(List<AnnotationNode> visible, List<AnnotationNode> invisible) {
        var result = new ArrayList<AnnotationNode>();
        if (visible != null) result.addAll(visible);
        if (invisible != null) result.addAll(invisible);
        return result;
    }

    private static AnnotationNode annotation(List<AnnotationNode> visible, List<AnnotationNode> invisible, String desc) {
        return annotations(visible, invisible).stream().filter(a -> a.desc.equals(desc)).findFirst().orElse(null);
    }

    @SuppressWarnings("unchecked")
    private static <T> T value(AnnotationNode annotation, String key, T fallback) {
        if (annotation != null && annotation.values != null) {
            for (int i = 0; i < annotation.values.size(); i += 2) {
                if (annotation.values.get(i).equals(key)) return (T) annotation.values.get(i + 1);
            }
        }
        return fallback;
    }
}
