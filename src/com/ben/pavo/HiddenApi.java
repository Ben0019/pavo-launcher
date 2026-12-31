package com.ben.pavo;

import android.os.Build;
import android.util.Log;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Method;

import sun.misc.Unsafe;

/**
 * Minimal hidden-API invoker for the few framework calls that have no public
 * equivalent (SurfaceControl.Transaction#setSkipScreenshot). Adapted from
 * LSPosed's AndroidHiddenApiBypass (Apache-2.0), invoke-only path.
 */
final class HiddenApi {
    private static final String TAG = "PavoHiddenApi";

    private static final Unsafe unsafe;
    private static final long methodOffset;
    private static final long classOffset;
    private static final long artOffset;
    private static final long methodsOffset;
    private static final long artMethodSize;
    private static final long artMethodBias;
    private static final boolean ready;

    static {
        Unsafe u = null;
        long mo = 0L, co = 0L, ao = 0L, mso = 0L, size = 0L, bias = 0L;
        boolean ok = false;
        try {
            Method getUnsafe = Unsafe.class.getDeclaredMethod("getUnsafe");
            u = (Unsafe) getUnsafe.invoke(null);
            mo = u.objectFieldOffset(HiddenApiHelper.ExecutableMirror.class
                    .getDeclaredField("artMethod"));
            co = u.objectFieldOffset(HiddenApiHelper.ExecutableMirror.class
                    .getDeclaredField("declaringClass"));
            ao = u.objectFieldOffset(HiddenApiHelper.MethodHandleMirror.class
                    .getDeclaredField("artFieldOrMethod"));
            mso = u.objectFieldOffset(HiddenApiHelper.ClassMirror.class
                    .getDeclaredField("methods"));

            Method mA = HiddenApiHelper.NeverCall.class.getDeclaredMethod("a");
            Method mB = HiddenApiHelper.NeverCall.class.getDeclaredMethod("b");
            mA.setAccessible(true);
            mB.setAccessible(true);
            MethodHandle mhA = MethodHandles.lookup().unreflect(mA);
            MethodHandle mhB = MethodHandles.lookup().unreflect(mB);
            long aAddr = u.getLong(mhA, ao);
            long bAddr = u.getLong(mhB, ao);
            long aMethods = u.getLong(HiddenApiHelper.NeverCall.class, mso);
            size = bAddr - aAddr;
            bias = aAddr - aMethods - size;
            ok = size > 0 && Build.VERSION.SDK_INT >= 28;
        } catch (Throwable t) {
            Log.w(TAG, "Hidden API bridge unavailable", t);
        }
        unsafe = u;
        methodOffset = mo;
        classOffset = co;
        artOffset = ao;
        methodsOffset = mso;
        artMethodSize = size;
        artMethodBias = bias;
        ready = ok;
    }

    private HiddenApi() {}

    static boolean available() {
        return ready && unsafe != null;
    }

    /**
     * Calls a hidden method on {@code clazz}. The argument list must match the
     * Java method's parameters (as {@link Method#invoke} would receive them).
     */
    static Object invoke(Class<?> clazz, Object thiz, String methodName,
            Object... args) throws Exception {
        if (!available()) throw new NoSuchMethodException(methodName);
        Method stub = HiddenApiHelper.InvokeStub.class.getDeclaredMethod(
                "invoke", Object[].class);
        stub.setAccessible(true);
        long methods = unsafe.getLong(clazz, methodsOffset);
        if (methods == 0) throw new NoSuchMethodException(methodName);
        int count = unsafe.getInt(methods);
        for (int i = 0; i < count; i++) {
            long method = methods + i * artMethodSize + artMethodBias;
            unsafe.putLong(stub, methodOffset, method);
            if (!methodName.equals(stub.getName())) continue;
            Class<?>[] params = stub.getParameterTypes();
            if (HiddenApiHelper.checkArgsForInvokeMethod(params, args)) {
                return stub.invoke(thiz, args);
            }
        }
        throw new NoSuchMethodException(clazz.getName() + "." + methodName);
    }
}
