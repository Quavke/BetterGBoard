package dev.jason.gboardpatches.patches.gboard.features.yandext9

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import dev.jason.gboardpatches.patches.gboard.shared.GboardFieldTarget
import dev.jason.gboardpatches.patches.gboard.shared.GboardMethodTarget
import dev.jason.gboardpatches.patches.gboard.shared.addHelperMethodIfMissing
import dev.jason.gboardpatches.patches.gboard.shared.applyEntryLifecycleDelegate
import dev.jason.gboardpatches.patches.gboard.shared.applyVoidExitLifecycleDelegate
import dev.jason.gboardpatches.patches.gboard.shared.findMutableMethodOrThrow
import dev.jason.gboardpatches.patches.gboard.shared.generated.GboardVersionBindings
import dev.jason.gboardpatches.patches.gboard.shared.isMethodReference
import dev.jason.gboardpatches.patches.gboard.shared.mutableClass
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeAbiCatalog
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeCallEmitter
import dev.jason.gboardpatches.patches.gboard.shared.runtimeabi.RuntimeCallId
import dev.jason.gboardpatches.patches.shared.Constants.COMPATIBILITY_GBOARD

internal val gboardYandexT9LifecyclePatch = bytecodePatch(
    description = "在 Gboard input session lifecycle 與 SoftKeyboardView 觸控分發加入 Yandex T9 薄 delegate。",
) {
    compatibleWith(COMPATIBILITY_GBOARD)
    dependsOn(gboardYandexT9ExtensionPatch)

    execute {
        // Resolve admitted bindings only when this contribution executes. A sparse build
        // must still be able to load the patch class when Yandex T9 is unselected.
        val inputViewField = GboardVersionBindings.calculatorInputView
        val onStartInputViewTarget = GboardVersionBindings.calculatorInputStart
        val onUpdateSelectionTarget = GboardVersionBindings.calculatorSelection
        val onFinishInputViewTarget = GboardVersionBindings.editingApOnfinishinputview
        val onWindowHiddenTarget = GboardVersionBindings.calculatorHidden
        val softKeyboardTouchTarget = GboardVersionBindings.clipboardSelectAllTouch
        val headerTouchTarget = GboardVersionBindings.swipeDismissHeaderDispatch

        val inputView = inputViewField.resolve(this)
        check(!AccessFlags.STATIC.isSet(inputView.accessFlags)) {
            "Expected instance field for Yandex T9 input view: ${inputViewField.reference}"
        }
        check(
            isYandexT9HostCompatible(inputView.type) { type ->
                runCatching { mutableClass(type).superclass }.getOrNull()
            },
        ) {
            "Yandex T9 host ${inputView.type} must inherit from $FRAME_LAYOUT_TYPE"
        }
        check(
            isTypeAssignableTo(
                onUpdateSelectionTarget.ownerDescriptor,
                setOf(inputViewField.ownerDescriptor),
            ) { type ->
                runCatching { mutableClass(type).superclass }.getOrNull()
            },
        ) {
            "Yandex T9 selection owner ${onUpdateSelectionTarget.ownerDescriptor} " +
                "must match or extend ${inputViewField.ownerDescriptor}"
        }

        check(
            isTypeAssignableTo(
                onStartInputViewTarget.ownerDescriptor,
                setOf(inputViewField.ownerDescriptor),
            ) { type ->
                runCatching { mutableClass(type).superclass }.getOrNull()
            },
        ) {
            "Yandex T9 startInputView owner ${onStartInputViewTarget.ownerDescriptor} " +
                "must match or extend ${inputViewField.ownerDescriptor}"
        }

        wrapOnStartInputView(onStartInputViewTarget, inputViewField)

        val updateSelection = findMutableMethodOrThrow(onUpdateSelectionTarget)
        check(
            onUpdateSelectionTarget.parameterTypes == UPDATE_SELECTION_PARAMETER_TYPES &&
                onUpdateSelectionTarget.returnType == "V",
        ) {
            "Unexpected onUpdateSelection signature: ${onUpdateSelectionTarget.reference}"
        }
        val selectionRegisterCount = updateSelection.requireInstanceImplementation().registerCount
        check(
            selectionRegisterCount in
                MIN_UPDATE_SELECTION_REGISTERS..MAX_UPDATE_SELECTION_35C_REGISTERS,
        ) {
            "Unexpected register count in ${onUpdateSelectionTarget.reference}: $selectionRegisterCount"
        }
        onUpdateSelectionTarget.ownerClass(this).addHelperMethodIfMissing(
            name = SELECTION_HELPER_NAME,
            parameterTypes = listOf("I", "I"),
            returnType = "V",
            accessFlags = AccessFlags.PRIVATE.value or AccessFlags.FINAL.value,
            registerCount = SELECTION_HELPER_REGISTER_COUNT,
            body = selectionHelperBody(inputViewField),
        )
        updateSelection.applyYandexT9SelectionEntryDelegate(onUpdateSelectionTarget)

        findMutableMethodOrThrow(onFinishInputViewTarget)
            .applyEntryLifecycleDelegate(RuntimeCallId.YANDEX_T9_RUNTIME_ON_FINISH_INPUT_VIEW)

        findMutableMethodOrThrow(onWindowHiddenTarget)
            .applyVoidExitLifecycleDelegate(
                RuntimeCallId.YANDEX_T9_RUNTIME_ON_INPUT_WINDOW_HIDDEN,
                "",
            )

        wrapSoftKeyboardTouch(softKeyboardTouchTarget)
        wrapHeaderHolderTouch(headerTouchTarget)
    }
}

internal fun isYandexT9HostCompatible(
    startType: String,
    superclassOf: (String) -> String?,
): Boolean = isTypeAssignableTo(startType, setOf(FRAME_LAYOUT_TYPE), superclassOf)

internal fun isYandexT9ViewCompatible(
    startType: String,
    superclassOf: (String) -> String?,
): Boolean = isTypeAssignableTo(startType, ANDROID_VIEW_BASE_TYPES, superclassOf)

private fun isTypeAssignableTo(
    startType: String,
    acceptedTypes: Set<String>,
    superclassOf: (String) -> String?,
): Boolean {
    var current: String? = startType
    val visited = mutableSetOf<String>()
    while (current != null && visited.add(current)) {
        if (current in acceptedTypes) {
            return true
        }
        current = superclassOf(current)
    }
    return false
}

/**
 * Wraps `onStartInputView(EditorInfo, boolean)` so the runtime delegate always executes after the
 * stock method returns with the original unmodified `p0..p2` parameter registers and the live
 * `InputView` field read from `p0`.
 */
private fun BytecodePatchContext.wrapOnStartInputView(
    binding: GboardMethodTarget,
    inputViewField: GboardFieldTarget,
) {
    check(binding.parameterTypes == listOf(EDITOR_INFO_TYPE, "Z") && binding.returnType == "V") {
        "Unexpected onStartInputView signature: ${binding.reference}"
    }
    val clazz = binding.ownerClass(this)
    val target = binding.resolve(clazz)
    val abi = RuntimeAbiCatalog.abi(RuntimeCallId.YANDEX_T9_RUNTIME_ON_INPUT_VIEW_STARTED)
    val hasStockHelper = clazz.methods.any { it.name == STOCK_START_INPUT_VIEW_HELPER_NAME }
    val hasRuntimeCall = clazz.methods.any { method ->
        method.implementation?.instructions?.any { it.isMethodReference(abi.reference) } == true
    }
    if (hasStockHelper || hasRuntimeCall) {
        check(hasStockHelper && hasRuntimeCall) {
            "Malformed Yandex T9 onStartInputView wrapper in ${binding.reference}"
        }
        return
    }

    val stock = target.requireInstanceImplementation()
    val owner = binding.ownerDescriptor
    clazz.methods.add(
        ImmutableMethod(
            owner,
            STOCK_START_INPUT_VIEW_HELPER_NAME,
            target.parameters,
            binding.returnType,
            AccessFlags.PRIVATE.value or AccessFlags.FINAL.value,
            target.annotations,
            target.hiddenApiRestrictions,
            stock,
        ).toMutable(),
    )
    check(clazz.methods.remove(target)) {
        "Could not replace ${binding.reference} with Yandex T9 wrapper"
    }
    clazz.addHelperMethodIfMissing(
        name = binding.name,
        parameterTypes = binding.parameterTypes,
        returnType = binding.returnType,
        accessFlags = target.accessFlags,
        registerCount = binding.parameterTypes.size + 2,
        body = """
            invoke-direct/range {p0 .. p2}, $owner->$STOCK_START_INPUT_VIEW_HELPER_NAME${binding.descriptor}

            iget-object v0, p0, ${inputViewField.reference}

            ${RuntimeCallEmitter.invoke(
                RuntimeCallId.YANDEX_T9_RUNTIME_ON_INPUT_VIEW_STARTED,
                "p0, v0, p1, p2",
            )}

            return-void
        """.trimIndent(),
    )
}

/**
 * Wraps `SoftKeyboardView.dispatchTouchEvent(MotionEvent)` using a dedicated local scratch
 * register (`v0`) and private stock delegate so it composes cleanly in any order with other touch
 * interceptors such as Clipboard Select All.
 */
private fun BytecodePatchContext.wrapSoftKeyboardTouch(binding: GboardMethodTarget) {
    wrapTouchDispatch(
        binding = binding,
        callId = RuntimeCallId.YANDEX_T9_RUNTIME_INTERCEPT_SOFT_KEYBOARD_TOUCH,
        stockHelperName = STOCK_TOUCH_HELPER_NAME,
        continueLabel = "yandex_t9_continue_touch",
        targetDescription = "SoftKeyboardView",
    )
}

/**
 * Wraps `KeyboardViewHolder.dispatchTouchEvent(MotionEvent)` using the same composable
 * private-helper wrapper pattern so it composes cleanly with `GboardSwipeDismissBytecodePatch`
 * regardless of patch application order.
 */
private fun BytecodePatchContext.wrapHeaderHolderTouch(binding: GboardMethodTarget) {
    wrapTouchDispatch(
        binding = binding,
        callId = RuntimeCallId.YANDEX_T9_RUNTIME_INTERCEPT_HEADER_TOUCH,
        stockHelperName = STOCK_HEADER_TOUCH_HELPER_NAME,
        continueLabel = "yandex_t9_continue_header_touch",
        targetDescription = "KeyboardViewHolder",
    )
}

private fun BytecodePatchContext.wrapTouchDispatch(
    binding: GboardMethodTarget,
    callId: RuntimeCallId,
    stockHelperName: String,
    continueLabel: String,
    targetDescription: String,
) {
    check(binding.parameterTypes == listOf(MOTION_EVENT_TYPE) && binding.returnType == "Z") {
        "Unexpected $targetDescription touch signature: ${binding.reference}"
    }
    check(
        isYandexT9ViewCompatible(binding.ownerDescriptor) { type ->
            runCatching { mutableClass(type).superclass }.getOrNull()
        },
    ) {
        "Yandex T9 touch target ${binding.ownerDescriptor} must inherit from $VIEW_TYPE"
    }
    val clazz = binding.ownerClass(this)
    val target = binding.resolve(clazz)
    val abi = RuntimeAbiCatalog.abi(callId)
    val hasStockHelper = clazz.methods.any { it.name == stockHelperName }
    val hasInterceptCall = clazz.methods.any { method ->
        method.implementation?.instructions?.any { it.isMethodReference(abi.reference) } == true
    }
    if (hasStockHelper || hasInterceptCall) {
        check(hasStockHelper && hasInterceptCall) {
            "Malformed Yandex T9 touch wrapper in ${binding.reference}"
        }
        return
    }

    val stock = target.requireInstanceImplementation()
    val owner = binding.ownerDescriptor
    clazz.methods.add(
        ImmutableMethod(
            owner,
            stockHelperName,
            target.parameters,
            binding.returnType,
            AccessFlags.PRIVATE.value or AccessFlags.FINAL.value,
            target.annotations,
            target.hiddenApiRestrictions,
            stock,
        ).toMutable(),
    )
    check(clazz.methods.remove(target)) {
        "Could not replace ${binding.reference} with Yandex T9 touch wrapper"
    }
    clazz.addHelperMethodIfMissing(
        name = binding.name,
        parameterTypes = binding.parameterTypes,
        returnType = binding.returnType,
        accessFlags = target.accessFlags,
        registerCount = binding.parameterTypes.size + 2,
        body = """
            ${RuntimeCallEmitter.invoke(callId, "p0 .. p1")}
            move-result v0
            if-eqz v0, :$continueLabel
            return v0
            :$continueLabel
            invoke-direct/range {p0 .. p1}, $owner->$stockHelperName${binding.descriptor}
            move-result v0
            return v0
        """.trimIndent(),
    )
}

private fun MutableMethod.applyYandexT9SelectionEntryDelegate(target: GboardMethodTarget) {
    val helperReference = "${target.ownerDescriptor}->$SELECTION_HELPER_NAME(II)V"
    val instructions = implementation?.instructions
        ?: error("No instructions in $definingClass->$name")
    val existing = instructions.count { it.isMethodReference(helperReference) }
    if (existing > 0) {
        check(existing == 1) {
            "Duplicate Yandex T9 selection delegate in $definingClass->$name"
        }
        return
    }
    addInstructions(
        0,
        "invoke-direct {p0, p3, p4}, $helperReference",
    )
}

private fun selectionHelperBody(inputViewField: GboardFieldTarget): String = """
    iget-object v0, p0, ${inputViewField.reference}

    ${RuntimeCallEmitter.invoke(
        RuntimeCallId.YANDEX_T9_RUNTIME_ON_SELECTION_UPDATED,
        "p0, v0, p1, p2",
    )}

    return-void
""".trimIndent()

private fun MutableMethod.requireInstanceImplementation() = checkNotNull(implementation) {
    "Missing implementation in $definingClass->$name"
}.also {
    check(!AccessFlags.STATIC.isSet(accessFlags)) {
        "Expected instance method $definingClass->$name"
    }
}

private const val MIN_UPDATE_SELECTION_REGISTERS = 7
private const val MAX_UPDATE_SELECTION_35C_REGISTERS = 18
private const val SELECTION_HELPER_REGISTER_COUNT = 4
private const val SELECTION_HELPER_NAME = "gboardPatchesYandexT9Selection"
private const val STOCK_START_INPUT_VIEW_HELPER_NAME = "gboardPatchesYandexT9StockOnStartInputView"
private const val STOCK_TOUCH_HELPER_NAME = "gboardPatchesYandexT9StockTouch"
private const val STOCK_HEADER_TOUCH_HELPER_NAME = "gboardPatchesYandexT9StockHeaderTouch"
private const val EDITOR_INFO_TYPE = "Landroid/view/inputmethod/EditorInfo;"
private const val MOTION_EVENT_TYPE = "Landroid/view/MotionEvent;"
private const val FRAME_LAYOUT_TYPE = "Landroid/widget/FrameLayout;"
private const val VIEW_TYPE = "Landroid/view/View;"
private val UPDATE_SELECTION_PARAMETER_TYPES = listOf("I", "I", "I", "I", "I", "I")
private val ANDROID_VIEW_BASE_TYPES = setOf(
    VIEW_TYPE,
    "Landroid/view/ViewGroup;",
    FRAME_LAYOUT_TYPE,
    "Landroid/widget/LinearLayout;",
    "Landroid/widget/RelativeLayout;",
)
