// SPDX-License-Identifier: AGPL-3.0-only
package com.codepilot1c.core.edt.editor;

import java.lang.reflect.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.List;
import java.nio.file.Path;
import org.eclipse.swt.graphics.*;
import org.eclipse.swt.widgets.*;
import com._1c.g5.v8.bm.integration.*;
import com._1c.g5.v8.bm.core.IBmTransaction;
import com._1c.g5.v8.dt.form.model.Form;
import com._1c.g5.v8.dt.form.model.NativeRenderEvent;
import com._1c.g5.v8.dt.platform.version.IRuntimeVersionSupport;
import org.eclipse.core.runtime.IProgressMonitor;

/** Scoped SDK adapter: paint the existing renderer cache into owned buffers, then restore HWND output.
 * Does not replace editor fields or the global layout service/buffered-render setting.
 */
final class NativeFormRaster {
    record Raster(ImageData image,String id){}
    private static final long MAX_BUFFER=64L*1024*1024;
    private static final String LAYOUT_MODEL = "com._1c.g5.v8.dt.form.layout.model.";
    private static final String DESCRIPTION = LAYOUT_MODEL + "description.";
    private static final String TARGET = LAYOUT_MODEL + "calculation.context.LFTargetPlatform";
    private static final String VERSION = "com._1c.g5.v8.dt.platform.version.Version";
    private static final String STRING = "java.lang.String";

    record Contract(Constructor<?> service, Class<?> renderer, Method create, RendererCallbacks callbacks,
                    Method deserialize) {}

    @FunctionalInterface interface RenderPass {
        String capture(Object[] args) throws Exception;
    }

    /** Exact callback identities accepted for the shared EDT renderer. */
    record RendererCallbacks(Method getFormWindow, Method getParentWindow, Method getPopupWindows,
                             Method getActionListContent, Method addPopupWindow, Method setSelectedElements,
                             Method render) {
        Object proxy(Class<?> renderer, Object delegate, NativeRasterExchange<?> exchange,
                     Runnable invalidate, Callable<?> addPopup, RenderPass capture) {
            return Proxy.newProxyInstance(renderer.getClassLoader(), new Class<?>[]{renderer}, (proxy, method, args) -> {
                if (method.getDeclaringClass() == Object.class) {
                    return switch (method.getName()) {
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> "EDT Bridge scoped native raster";
                    };
                }
                exchange.checkFailure();
                try {
                    if (method.equals(setSelectedElements)) return null; // Keep EDT's pending selection intact.
                    if (method.equals(addPopupWindow)) return addPopup.call();
                    if (method.equals(render)) return capture.capture(args);
                    if (method.equals(getFormWindow) || method.equals(getParentWindow)) {
                        return invoke(method, delegate, args);
                    }
                    if (method.equals(getPopupWindows)) return List.copyOf((List<?>) invoke(method, delegate, args));
                    if (method.equals(getActionListContent)) {
                        String[] content = (String[]) invoke(method, delegate, args);
                        return content == null ? null : content.clone();
                    }
                    throw new FormProjectionGeneration.Unverified(NativeFormSdk.RASTER, method.toString());
                } catch (Exception error) {
                    exchange.reject(error);
                    invalidate.run();
                    throw error;
                }
            });
        }
    }

    static Contract contract(ClassLoader loader) throws Exception {
        if (!"win32".equals(org.eclipse.swt.SWT.getPlatform())) return null;
        String reason = NativeFormSdk.RASTER;
        String layout = NativeFormSdk.LAYOUT;
        Class<?> renderService = NativeFormSdk.type(loader, layout + "NativeRenderService", reason);
        var buffered = NativeFormSdk.method(renderService, reason, "isBufferedRender", "boolean", true);
        if (Boolean.TRUE.equals(invoke(buffered, null, new Object[0]))) return null;

        Class<?> service = NativeFormSdk.type(loader, layout + "HippoLayoutService", reason);
        Constructor<?> constructor;
        try { constructor = service.getConstructor(); }
        catch (NoSuchMethodException error) {
            throw new FormProjectionGeneration.Unverified(reason, service.getName() + "#<init>()");
        }
        Class<?> renderer = NativeFormSdk.type(loader, layout + "ILayoutRenderService", reason);
        if (!renderer.isInterface()) {
            throw new FormProjectionGeneration.Unverified(reason, renderer.getName() + " interface");
        }
        Class<?> result = NativeFormSdk.type(loader, layout + "NativeFormData", reason);
        var create = NativeFormSdk.method(service, reason, "createHippoSession", layout + "IHippoLayModelSession", false,
                "com._1c.g5.v8.bm.core.IBmTransaction", NativeFormSdk.FORM, layout + "LayoutTransformationService",
                renderer.getName(), LAYOUT_MODEL + "platform.IPlatformVisualComputer", NativeFormSdk.MAPPING,
                DESCRIPTION + "ClientInterfaceVariant", DESCRIPTION + "ClientInterfaceTheme", TARGET,
                DESCRIPTION + "ClientInterfaceScale", "int", "int", "boolean", "int", "int", "int", "int", "boolean",
                VERSION, NativeFormSdk.EVENT, "boolean");
        var render = NativeFormSdk.method(renderer, reason, "render", STRING, false,
                "long", STRING, STRING, NativeFormSdk.EVENT, STRING, STRING, TARGET, DESCRIPTION + "ClientInterfaceScale",
                DESCRIPTION + "ClientInterfaceVariant", DESCRIPTION + "ClientInterfaceTheme", DESCRIPTION + "ClientOSInfo",
                LAYOUT_MODEL + "transformation.context.HorStrategy", "int", "int", "int", "int", "int", "boolean",
                "int", "int", "int", "int", "boolean", VERSION, STRING, "com._1c.g5.v8.dt.metadata.mdclass.CompatibilityMode",
                STRING, STRING, STRING, "boolean");
        var deserialize = NativeFormSdk.method(result, reason, "deserialize", result.getName(), true, STRING);
        String composite = "org.eclipse.swt.widgets.Composite";
        String list = "java.util.List";
        var callbacks = new RendererCallbacks(
                NativeFormSdk.method(renderer, reason, "getFormWindow", composite, false),
                NativeFormSdk.method(renderer, reason, "getParentWindow", composite, false),
                NativeFormSdk.method(renderer, reason, "getPopupWindows", list, false),
                NativeFormSdk.method(renderer, reason, "getActionListContent", "[Ljava.lang.String;", false,
                        "com._1c.g5.v8.dt.formnative.platformdata.IPlatformFormActionListContentProvider$ActionListType",
                        VERSION),
                NativeFormSdk.method(renderer, reason, "addPopupWindow", "void", false),
                NativeFormSdk.method(renderer, reason, "setSelectedElements", "void", false, list),
                render);
        return new Contract(constructor, renderer, create, callbacks, deserialize);
    }
    private static Object field(Object receiver,String name)throws Exception{return EdtEditorService.field(receiver,name);}
    private static Object call(Object receiver,String name)throws Exception{return EdtEditorService.call(receiver,name,new Class<?>[0]);}
    static Raster capture(NativeFormProjection.Context context,Object mapping)throws Exception {
        if(mapping==null||!context.available()||!context.nativeLock.tryLock())throw new FormProjectionGeneration.Unverified("native_capture_not_ready");
        Path folder=null;
        try {
            Object representation=context.projection.representation();
            Object installed=context.session(),layout=context.layout();
            Object installedImage=field(representation,"formImageData");
            if(installedImage instanceof ImageData image){
                if(image.width<1||image.height<1||(long)image.width*image.height>8_000_000)throw new FormProjectionGeneration.Unverified("native_capture_size_limit");
                return new Raster((ImageData)image.clone(),UUID.randomUUID().toString());
            }
            Contract sdk = context.rasterContract;
            if (sdk == null) throw new FormProjectionGeneration.Unverified("native_capture_buffered_image_unavailable");
            Control control=(Control)field(representation,"formNativeComposite");
            if(control.isDisposed()||!control.isVisible()||control.getSize().x<1||control.getSize().y<1)throw new FormProjectionGeneration.Unverified("native_capture_control_unavailable");
            Object delegate=field(representation,"renderService");
            if(delegate==null)throw new FormProjectionGeneration.Unverified("native_capture_renderer_unavailable");
            Object rendererIdentity=field(delegate,"visualizerLoader");
            if(rendererIdentity==null)throw new FormProjectionGeneration.Unverified("native_capture_cache_unavailable");
            var callbacks = sdk.callbacks();
            Point size=((Control)field(representation,"scrolledComposite")).getSize();
            int width=((Number)call(layout,"getWidth")).intValue(),height=((Number)call(layout,"getHeight")).intValue();
            long capacity=Math.multiplyExact(Math.multiplyExact((long)Math.max(width,size.x)+1000,(long)Math.max(height,size.y)+1000),4);
            if(capacity<1||capacity>MAX_BUFFER)throw new FormProjectionGeneration.Unverified("native_capture_size_limit");
            var popups = (List<?>) invoke(callbacks.getPopupWindows(), delegate, null);
            if(popups.size()>NativeRasterPopupPool.LIMIT)throw new FormProjectionGeneration.Unverified("native_capture_popup_limit");
            Path parent=context.file.getWorkspace().getRoot().getLocation().toFile().toPath().resolve(".metadata/.plugins/com.codepilot1c.core/editor-capture-buffers");
            Files.createDirectories(parent);folder=Files.createTempDirectory(parent,"capture-");
            Path pixels=folder.resolve("form.bin"),popup=folder.resolve("popup.bin");
            allocate(pixels,capacity);allocate(popup,NativeRasterPopupPool.LIMIT*16L*1000*1000);
            var exchange=new NativeRasterExchange<ImageData>();
            Object proxy = callbacks.proxy(sdk.renderer(), delegate, exchange, () -> NativeFormProjection.invalidate(context),
                    () -> {
                        if (invoke(callbacks.getFormWindow(), delegate, null) != control) {
                            throw new FormProjectionGeneration.Unverified("native_capture_popup_owner_changed");
                        }
                        NativeRasterPopupPool.grow(
                                () -> (List<?>) invoke(callbacks.getPopupWindows(), delegate, null),
                                () -> invoke(callbacks.addPopupWindow(), delegate, null),
                                child -> child instanceof Control widget && !widget.isDisposed()
                                        && widget.getParent() == control && !widget.getVisible());
                        return null;
                    }, args -> {
                        if (!Boolean.TRUE.equals(args[29])) {
                            throw new FormProjectionGeneration.Unverified("native_capture_cache_contract_changed");
                        }
                        Object[] buffered = args.clone();
                        buffered[1] = pixels.toString();
                        buffered[2] = popup.toString();
                        return exchange.paint(() -> (String) invoke(callbacks.render(), delegate, buffered), response -> {
                            Object parsed = invoke(sdk.deserialize(), null, new Object[]{response});
                            Object data = call(parsed, "getFormData");
                            int w = ((Number) call(data, "getOffscreenFormWidth")).intValue();
                            int h = ((Number) call(data, "getOffscreenFormHeight")).intValue();
                            int stride = ((Number) call(data, "getOffscreenFormStride")).intValue();
                            if (w != width || h != height) {
                                throw new FormProjectionGeneration.Unverified("native_capture_layout_dimensions_changed");
                            }
                            return NativeRasterPixels.read(pixels, w, h, stride, capacity);
                        }, () -> {
                            Object restored = invoke(callbacks.render(), delegate, args);
                            if (!(restored instanceof String response) || response.isBlank()) {
                                throw new IllegalStateException("Native renderer did not acknowledge HWND restore");
                            }
                            Object parsed = invoke(sdk.deserialize(), null, new Object[]{response});
                            if (call(parsed, "getFormData") == null) {
                                throw new IllegalStateException("Invalid native restore receipt");
                            }
                            return null;
                        });
                    });
            IBmModel model=(IBmModel)field(representation,"bmModel");Form form=(Form)context.input();
            Object version=((IRuntimeVersionSupport)field(representation,"versionSupport")).getRuntimeVersion(form);
            Object theme=field(representation,"themeProjection"),visual=call(theme,"getPlatformVisualComputer");
            boolean large=(Boolean)call(call(theme,"getHippoTheme"),"isLargeFont");
            try {
                model.executeAndRollback(new AbstractBmTask<Void>("EDT Bridge native capture") {
                    public Void execute(IBmTransaction transaction,IProgressMonitor monitor){
                        Object session=null;
                        try {
                            Object service=sdk.service().newInstance();
                            session=invoke(sdk.create(),service,new Object[]{transaction,form,field(representation,"transformatorService"),proxy,visual,mapping,field(representation,"interfaceVariant"),field(representation,"interfaceTheme"),field(representation,"targetPlatform"),field(representation,"interfaceScale"),size.x,size.y,field(representation,"isRotated"),field(representation,"mobileDeviceIndex"),field(representation,"mobileScaleIndex"),field(representation,"resolutionIndex"),field(representation,"scaleIndex"),large,version,NativeRenderEvent.buildUpdateEvent(),true});
                            return null;
                        }catch(Exception error){throw new IllegalStateException("Native raster capture failed",error);}
                        finally{if(session!=null)try{call(session,"dispose");}catch(Exception error){throw new IllegalStateException("Native capture session disposal failed",error);}}
                    }
                });
            } catch (Exception error) {
                exchange.checkFailure();
                throw error;
            }
            ImageData captured=exchange.require();
            if(field(delegate,"visualizerLoader")!=rendererIdentity||context.session()!=installed||context.layout()!=layout||!context.installed(installed,layout))throw new FormProjectionGeneration.Unverified("native_capture_generation_changed");
            return new Raster(captured,UUID.randomUUID().toString());
        }finally {
            context.nativeLock.unlock();
            if(folder!=null){Files.deleteIfExists(folder.resolve("form.bin"));Files.deleteIfExists(folder.resolve("popup.bin"));Files.delete(folder);}
        }
    }
    private static void allocate(Path path,long bytes)throws Exception {
        try(var channel=FileChannel.open(path,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)){channel.position(bytes-1);channel.write(ByteBuffer.wrap(new byte[]{0}));}
    }
    private static Object invoke(Method method,Object receiver,Object[] args)throws Exception {
        try{return method.invoke(receiver,args);}catch(InvocationTargetException error){if(error.getCause() instanceof Exception cause)throw cause;if(error.getCause() instanceof Error cause)throw cause;throw error;}
    }
}
