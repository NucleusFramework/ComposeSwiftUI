// The iPhone side of the simulator: a library loaded into an app built for the iOS Simulator, which then runs as an
// ordinary process of the Mac, on the UIKit and SwiftUI of the iOS Simulator runtime of Xcode, with no simulator booted.
//
// What the daemons of a booted simulator do for an app (its scene, its screen, its touches, its display links) is done
// here; what only the Mac can do (Metal, IOSurface, the services of the runtime) comes from SimulatorHost.m, the process
// that started this one, over an XPC connection. The code that lays out and draws the app is Apple's, unchanged.
//
// Private API, which is fine for a development tool: nothing of this goes into the app.

#import <IOSurface/IOSurfaceRef.h>
#import <Metal/Metal.h>
#import <QuartzCore/QuartzCore.h>
#import <UIKit/UIKit.h>
#import <mach-o/dyld.h>
#import <mach/mach.h>
#import <sys/sysctl.h>
#import <sys/time.h>
#import <objc/message.h>
#import <objc/runtime.h>
#import <dlfcn.h>
#import <notify.h>
#import <xpc/xpc.h>

#define SEND(T, ...) ((T (*)(id, SEL, ##__VA_ARGS__))objc_msgSend)
#define SEL_(name) NSSelectorFromString(@name)

@interface CAContext : NSObject
+ (instancetype)localContextWithOptions:(NSDictionary *)options;
@property(readonly) uint32_t contextId;
@property(strong) CALayer *layer;
@end

@interface CARenderer (Private)
- (void)setDestination:(id<MTLTexture>)texture;
@end

extern BOOL BKSDisplayServicesStart(void) __attribute__((weak_import));
extern xpc_connection_t machService(const char *, dispatch_queue_t, uint64_t) __asm__("_xpc_connection_create_mach_service") NS_RETURNS_RETAINED;
extern void serviceMain(xpc_connection_handler_t) __asm__("_xpc_main");
extern xpc_endpoint_t xpc_endpoint_create_mach_port_4sim(mach_port_t);
extern void xpc_connection_enable_sim2host_4sim(xpc_connection_t);
extern xpc_object_t surfaceObject(IOSurfaceRef) __asm__("_IOSurfaceCreateXPCObject") NS_RETURNS_RETAINED;

/** How long the app has been starting when it gets to [where]. */
static void mark(const char *where) {
    static int on = -1;
    if (on < 0) on = getenv("COMPOSE_SWIFTUI_SIMULATOR_DEBUG") != NULL;
    if (!on) return;
    struct kinfo_proc p; size_t n = sizeof p; struct timeval now;
    if (sysctl((int[]){CTL_KERN, KERN_PROC, KERN_PROC_PID, getpid()}, 4, &p, &n, NULL, 0)) return;
    gettimeofday(&now, NULL);
    fprintf(stderr, "simulator: %s after %ld ms\n", where, (now.tv_sec - p.kp_proc.p_starttime.tv_sec) * 1000 + (now.tv_usec - p.kp_proc.p_starttime.tv_usec) / 1000);
}

static CGSize size = {402, 874}; // points, in the current orientation
static CGFloat scale = 3;
/** The pixels of the screen, in portrait: those the app draws, but for the iPhone mini, whose screen shows them smaller. */
static CGSize panel;
static UIEdgeInsets insets = {62, 0, 34, 0};
static BOOL barHidden;
static CGRect sensors = {{153 + 2 / 3.0, 14}, {94 + 2 / 3.0, 36 + 2 / 3.0}}; // in portrait
static CGFloat corners = 62; // the radius of the corners of the display
static UIUserInterfaceIdiom idiom = UIUserInterfaceIdiomPhone;
static UIUserInterfaceStyle style = UIUserInterfaceStyleLight;
static UIInterfaceOrientation orientation = UIInterfaceOrientationPortrait;
static UIWindowScene *theScene;
static UIApplicationState away = UIApplicationStateActive;
static void leave(BOOL ends);
static void come(void);
/** A device that folds: its outer screen, or the inner one. */
static enum { PLAIN, FOLDED, OPEN } fold;
static UIContentSizeCategory category;
static NSHashTable<CAContext *> *contexts;
/** While the app starts, nobody waits for the display server, which is not there. */
static BOOL starting;

// MARK: - The connection to the Mac

static void received(xpc_object_t message);
static void shown(int64_t index);
static void updateStatusBar(void);
static void measureLuma(void);
static void replaceStatic(NSString *c, NSString *selector, id block);

/** The connection to the process that started this one, whose port it left in the registered ports of the task. */
static xpc_connection_t mac(void) {
    static xpc_connection_t c; static dispatch_once_t once;
    dispatch_once(&once, ^{
        mach_port_array_t ports = NULL; mach_msg_type_number_t n = 0;
        if (mach_ports_lookup(mach_task_self(), &ports, &n) != KERN_SUCCESS || !n || !ports[0]) return;
        c = xpc_connection_create_from_endpoint(xpc_endpoint_create_mach_port_4sim(ports[0]));
        xpc_connection_enable_sim2host_4sim(c);
        xpc_connection_set_event_handler(c, ^(xpc_object_t m) {
            // The app can be at work for a while: the display does not wait for it.
            if (xpc_get_type(m) == XPC_TYPE_DICTIONARY && !strcmp(xpc_dictionary_get_string(m, "kind") ?: "", "shown")) shown(xpc_dictionary_get_int64(m, "index"));
            else if (xpc_get_type(m) == XPC_TYPE_DICTIONARY) dispatch_async(dispatch_get_main_queue(), ^{ received(m); });
            else if (m == XPC_ERROR_CONNECTION_INVALID || m == XPC_ERROR_CONNECTION_INTERRUPTED) _exit(0); // The window was closed.
        });
        xpc_connection_resume(c);
    });
    return c;
}

static xpc_object_t message(const char *kind, const char *name) {
    xpc_object_t m = xpc_dictionary_create(NULL, NULL, 0);
    xpc_dictionary_set_string(m, "kind", kind);
    if (name) xpc_dictionary_set_string(m, "name", name);
    return m;
}

/** The endpoint of the service [name] on the Mac or in another process of the runtime, or nil. */
static xpc_endpoint_t endpoint(const char *name) {
    if (!name || !mac()) return nil;
    xpc_object_t r = xpc_connection_send_message_with_reply_sync(mac(), message("service", name));
    return xpc_get_type(r) == XPC_TYPE_DICTIONARY ? xpc_dictionary_get_value(r, "endpoint") : nil;
}

static void publish(const char *name, xpc_connection_t listener) {
    xpc_object_t m = message("publish", name);
    xpc_dictionary_set_value(m, "endpoint", xpc_endpoint_create(listener));
    xpc_connection_send_message(mac(), m);
}

static char named;

static xpc_connection_t connect(xpc_endpoint_t e, const char *name, dispatch_queue_t q) {
    xpc_connection_t c = xpc_connection_create_from_endpoint(e);
    objc_setAssociatedObject(c, &named, [NSData dataWithBytes:name length:strlen(name) + 1], OBJC_ASSOCIATION_RETAIN);
    if (q) xpc_connection_set_target_queue(c, q);
    return c;
}

/** A connection made from an endpoint has no name, which Security reads to choose the service to ask. */
static const char *simName(xpc_connection_t c) {
    NSData *name = objc_getAssociatedObject(c, &named);
    return name ? name.bytes : xpc_connection_get_name(c);
}

NS_RETURNS_RETAINED static xpc_connection_t simMachService(const char *name, dispatch_queue_t q, uint64_t flags) {
    if (flags & XPC_CONNECTION_MACH_SERVICE_LISTENER) {
        xpc_connection_t c = xpc_connection_create(NULL, q);
        publish(name, c);
        return c;
    }
    xpc_endpoint_t e = endpoint(name);
    return e ? connect(e, name, q) : machService(name, q, flags);
}

NS_RETURNS_RETAINED static xpc_connection_t simConnection(const char *name, dispatch_queue_t q) {
    xpc_endpoint_t e = endpoint(name);
    return e ? connect(e, name, q) : xpc_connection_create(name, q);
}

/** `xpc_main` of a service of the runtime, started by SimulatorHost and not by launchd. */
static void simServiceMain(xpc_connection_handler_t handler) {
    static xpc_connection_t listener;
    listener = xpc_connection_create(NULL, dispatch_get_main_queue());
    xpc_connection_set_event_handler(listener, ^(xpc_object_t peer) {
        if (xpc_get_type(peer) == XPC_TYPE_CONNECTION) handler(peer);
    });
    xpc_connection_resume(listener);
    publish(NSBundle.mainBundle.bundleIdentifier.UTF8String, listener);
    CFRunLoopRun();
}

// MARK: - Display links

/** A display link of this process: there is no display server to give one. All of them fire together, see [tick]. */
@interface SimulatorDisplayLink : CADisplayLink
@property (readonly) BOOL scrolls, active;
- (void)turn;
@end

static id display(void);
static void wake(void);
static NSMutableArray<SimulatorDisplayLink *> *links;
static CFTimeInterval frameTime;

@implementation SimulatorDisplayLink {
    id _target; SEL _action; BOOL _paused, _added; CAFrameRateRange _range; NSInteger _fps; id _info; CFTimeInterval _last;
    id _loop, _source; NSRunLoopMode _mode; _Atomic BOOL _waits;
}
+ (CADisplayLink *)linkTo:(id)target action:(SEL)action {
    SimulatorDisplayLink *l = class_createInstance(self, 0);
    l->_target = target; l->_action = action;
    (void)CFBridgingRetain(l); // Never freed: the memory CADisplayLink would free with it was never made.
    return l;
}
- (void)addToRunLoop:(NSRunLoop *)loop forMode:(NSRunLoopMode)mode {
    if (_added || !_target) return;
    _added = YES;
    if (loop != NSRunLoop.mainRunLoop) {
        // SwiftUI also draws on a thread of its own, whose loop waits for the link: it needs a source to stay there.
        CFRunLoopSourceContext nothing = {0};
        _loop = CFBridgingRelease(CFRetain(loop.getCFRunLoop));
        _source = CFBridgingRelease(CFRunLoopSourceCreate(NULL, 0, &nothing));
        CFRunLoopAddSource((__bridge CFRunLoopRef)_loop, (__bridge CFRunLoopSourceRef)_source, (__bridge CFRunLoopMode)mode);
        _mode = mode;
    }
    @synchronized (SimulatorDisplayLink.class) { if (!links) links = [NSMutableArray new]; [links addObject:self]; }
    wake();
}
- (void)removeFromRunLoop:(NSRunLoop *)loop forMode:(NSRunLoopMode)mode {
    _added = NO;
    @synchronized (SimulatorDisplayLink.class) { [links removeObjectIdenticalTo:self]; }
    if (_source) CFRunLoopSourceInvalidate((__bridge CFRunLoopSourceRef)_source);
    _source = nil; _loop = nil;
}
- (BOOL)scrolls { return [_target isKindOfClass:UIScrollView.class]; }
- (void)invalidate { [self removeFromRunLoop:nil forMode:nil]; _target = nil; }
/** Fires on the thread of its loop, unless the last time is still waiting there. */
- (void)turn {
    id loop = _loop;
    if (!loop) return [self fire];
    if (_paused || _waits) return;
    _waits = YES;
    CFRunLoopPerformBlock((__bridge CFRunLoopRef)loop, (__bridge CFStringRef)_mode, ^{ self->_waits = NO; [self fire]; });
    CFRunLoopWakeUp((__bridge CFRunLoopRef)loop);
}
- (void)fire {
    if (_paused || !_target) return;
    float fps = _fps > 0 ? _fps : _range.preferred > 0 ? _range.preferred : _range.maximum;
    if (fps > 0 && fps < 59 && frameTime - _last < 1.0 / fps - 0.004) return;
    _last = frameTime;
    id target = _target;
    SEND(void, id)(target, _action, self);
}
- (NSString *)description { return [NSString stringWithFormat:@"<SimulatorDisplayLink %p %@ %@>", self, [_target class], NSStringFromSelector(_action)]; }
- (CFTimeInterval)timestamp { return frameTime; }
- (CFTimeInterval)targetTimestamp { return frameTime + 1.0 / 60; }
- (CFTimeInterval)duration { return 1.0 / 60; }
- (BOOL)isPaused { return _paused; }
- (void)setPaused:(BOOL)paused { _paused = paused; if (!paused) wake(); }
- (BOOL)active { return _added && !_paused; }
- (NSInteger)preferredFramesPerSecond { return _fps; }
- (void)setPreferredFramesPerSecond:(NSInteger)fps { _fps = fps; }
- (CAFrameRateRange)preferredFrameRateRange { return _range; }
- (void)setPreferredFrameRateRange:(CAFrameRateRange)range { _range = range; }
- (NSInteger)frameInterval { return 1; }
- (void)setFrameInterval:(NSInteger)interval { }
- (NSInteger)minimumFrameDuration { return 1; }
- (NSInteger)actualFramesPerSecond { return 60; }
- (double)heartbeatRate { return 60; }
- (double)maximumRefreshRate { return 60; }
- (NSInteger)priority { return 0; }
- (void)setPriority:(NSInteger)priority { }
- (id)userInfo { return _info; }
- (void)setUserInfo:(id)info { _info = info; }
- (id)display { return display(); }
- (unsigned)highFrameRateReason { return 0; }
- (void)setHighFrameRateReason:(unsigned)reason { }
- (void)setHighFrameRateReasons:(const unsigned *)reasons count:(NSUInteger)count { }
- (double)localEarlyWakeupOffset { return 0; }
- (void)setLocalEarlyWakeupOffset:(double)offset { }
- (void)updateTimingUsingSystemIdentifier:(id)identifier { }
@end

// MARK: - The display

/** The display of the device, which only the display server could describe. What is not here is 0 or nil. */
static id display(void) {
    static id one; static dispatch_once_t once;
    dispatch_once(&once, ^{
        Class c = objc_allocateClassPair(NSClassFromString(@"CADisplay"), "SimulatorDisplay", 0);
        unsigned n = 0;
        Method *m = class_copyMethodList(NSClassFromString(@"CADisplay"), &n);
        for (unsigned i = 0; i < n; i++) {
            const char *type = method_getTypeEncoding(m[i]);
            NSString *name = NSStringFromSelector(method_getName(m[i]));
            if ([name isEqual:@"dealloc"] || [name hasPrefix:@"."]) continue;
            IMP zero = *type == 'd' || *type == 'f' ? imp_implementationWithBlock(^double(id me) { return 0; }) : *type == '{' ? imp_implementationWithBlock(^CGRect(id me) { return CGRectZero; }) : imp_implementationWithBlock(^id(id me) { return nil; });
            class_addMethod(c, method_getName(m[i]), zero, type);
        }
        free(m);
        void (^is)(NSString *, id) = ^(NSString *name, id block) { class_replaceMethod(c, NSSelectorFromString(name), imp_implementationWithBlock(block), method_getTypeEncoding(class_getInstanceMethod(c, NSSelectorFromString(name)))); };
        for (NSString *s in @[@"bounds", @"frame", @"safeBounds"]) is(s, ^CGRect(id me) { return CGRectMake(0, 0, MIN(size.width, size.height) * scale, MAX(size.width, size.height) * scale); });
        is(@"nativeSize", ^CGSize(id me) { return CGSizeMake(MIN(size.width, size.height) * scale, MAX(size.width, size.height) * scale); });
        for (NSString *s in @[@"refreshRate", @"hardwareRefreshRate", @"heartbeatRate"]) is(s, ^double(id me) { return 1.0 / 60; });
        for (NSString *s in @[@"immutableCopy", @"description"]) is(s, [s isEqual:@"description"] ? ^id(id me) { return @"<SimulatorDisplay>"; } : ^id(id me) { return me; });
        is(@"name", ^id(id me) { return @"LCD"; });
        is(@"deviceName", ^id(id me) { return @"primary"; });
        is(@"uniqueId", ^id(id me) { return @"main"; });
        is(@"nativeOrientation", ^id(id me) { return @"rot0"; });
        is(@"displayId", ^unsigned(id me) { return 1; });
        is(@"seed", ^unsigned(id me) { return 2; });
        is(@"connectionSeed", ^unsigned(id me) { return 1; });
        is(@"minimumFrameDuration", ^NSInteger(id me) { return 1; });
        is(@"pointScale", ^NSUInteger(id me) { return scale; });
        is(@"isSupported", ^BOOL(id me) { return YES; });
        is(@"supportsExtendedColors", ^BOOL(id me) { return YES; });
        for (NSString *s in @[@"minimumLogicalScale", @"maximumLogicalScale"]) is(s, ^double(id me) { return 1; });
        is(@"overscanAmount", ^double(id me) { return 0.9f; });
        objc_registerClassPair(c);
        one = class_createInstance(c, 0);
        (void)CFBridgingRetain(one);
    });
    return one;
}

@interface FBSDisplayMode : NSObject
- (id)_initWithWidth:(NSUInteger)w height:(NSUInteger)h scale:(NSUInteger)s refreshRate:(double)rate gamut:(NSInteger)gamut hdr:(NSInteger)hdr;
@end
@interface FBSDisplayPixelDensity : NSObject
- (id)initWithHorizontalPixelsPerInch:(double)h verticalPixelsPerInch:(double)v;
@end
@interface FBSDisplayIdentity : NSObject
- (id)_initWithType:(NSInteger)type UIKitMainLike:(BOOL)main displayID:(unsigned)display connectionType:(NSInteger)connection connectionSeed:(unsigned)seed pid:(int)pid external:(BOOL)external uniqueIdentifier:(NSString *)unique secure:(BOOL)secure alwaysConnected:(BOOL)always root:(id)root;
@end
@interface FBSDisplayConfiguration : NSObject
- (id)_initWithIdentity:(id)identity hardwareIdentifier:(NSString *)hardware name:(NSString *)name deviceName:(NSString *)device seed:(unsigned)seed comparable:(BOOL)comparable tags:(NSUInteger)tags currentMode:(id)mode preferredMode:(id)preferred otherModes:(id)others cloningSupported:(BOOL)cloning overscanned:(BOOL)overscanned overscanCompensation:(NSInteger)compensation safeOverscanRatio:(CGSize)ratio pixelSize:(CGSize)pixels nativeBounds:(CGRect)native bounds:(CGRect)bounds pixelDensity:(id)density latency:(double)latency originatingConfiguration:(id)origin validityCheck:(NSUInteger)check;
@end

/** The screen of the device as its display server describes it: the main one, built in, not a virtual one. */
static id displayConfiguration(void) {
    static id one;
    if (one) return one;
    CGSize p = CGSizeMake(MIN(size.width, size.height), MAX(size.width, size.height)), pixels = CGSizeMake(p.width * scale, p.height * scale);
    // The simulated display gives its width for its height: its densities are not those of its pixels.
    double pitch = atof(getenv("SIMULATOR_MAINSCREEN_PITCH") ?: "460");
    id mode = [[NSClassFromString(@"FBSDisplayMode") alloc] _initWithWidth:pixels.width height:pixels.height scale:scale refreshRate:60 gamut:1 hdr:0];
    id density = [[NSClassFromString(@"FBSDisplayPixelDensity") alloc] initWithHorizontalPixelsPerInch:pitch * pixels.width / pixels.height verticalPixelsPerInch:pitch * pixels.height / pixels.width];
    id identity = [[NSClassFromString(@"FBSDisplayIdentity") alloc] _initWithType:0 UIKitMainLike:YES displayID:1 connectionType:0 connectionSeed:0 pid:0 external:NO uniqueIdentifier:nil secure:NO alwaysConnected:YES root:nil];
    one = [[NSClassFromString(@"FBSDisplayConfiguration") alloc] _initWithIdentity:identity hardwareIdentifier:@"main" name:@"LCD" deviceName:@"primary" seed:2 comparable:YES tags:0 currentMode:mode preferredMode:nil otherModes:nil
        cloningSupported:NO overscanned:NO overscanCompensation:0 safeOverscanRatio:CGSizeMake(0.9f, 0.9f) pixelSize:pixels nativeBounds:(CGRect){CGPointZero, pixels} bounds:(CGRect){CGPointZero, p} pixelDensity:density latency:0 originatingConfiguration:nil validityCheck:0];
    if (!one) NSLog(@"simulator: no display configuration");
    return one;
}

// MARK: - The screen

static NSArray<UIWindow *> *allWindows(void) {
    return SEND(NSArray *, BOOL, BOOL)(UIWindow.class, SEL_("allWindowsIncludingInternalWindows:onlyVisibleWindows:"), YES, NO);
}

/** The window in [c]: UIKit puts the layer of a window in layers of its own, the first being the root of the context. */
static UIWindow *windowOf(CAContext *c) {
    for (UIWindow *w in allWindows()) for (CALayer *l = w.layer; l; l = l.superlayer) if (l == c.layer) return w;
    return nil;
}

static CAContext *contextOf(UIWindow *w) {
    for (CAContext *c in contexts) if (windowOf(c) == w) return c;
    return nil;
}

/**
 * A CARenderer draws the contents of the layers from the bottom up. Turning over the geometry of the root turns them
 * back, and its transform puts the geometry back as it was, so points convert as on a device.
 */
static void keepUpright(CAContext *c) {
    // UIKit gives the root its transform back when it presents a popover, or turns.
    CATransform3D turn = CATransform3DMakeScale(1, -1, 1);
    if (c.layer.geometryFlipped && CATransform3DEqualToTransform(c.layer.transform, turn)) return;
    [CATransaction begin]; [CATransaction setDisableActions:YES];
    c.layer.geometryFlipped = YES;
    c.layer.transform = turn;
    [CATransaction commit];
}

static BOOL upsideDown(CALayer *l) {
    BOOL flipped = NO;
    for (; l; l = l.superlayer) flipped ^= l.geometryFlipped;
    return flipped;
}

/** The contexts of the visible windows, the lowest first. */
static NSArray<CAContext *> *visibleContexts(void) {
    NSMutableArray *found = [NSMutableArray new];
    for (CAContext *c in contexts) {
        UIWindow *w = windowOf(c);
        if (!w || w.hidden) continue;
        keepUpright(c);
        [found addObject:c];
    }
    NSArray *order = allWindows();
    [found sortUsingComparator:^NSComparisonResult(CAContext *a, CAContext *b) {
        UIWindow *x = windowOf(a), *y = windowOf(b);
        if (x.windowLevel != y.windowLevel) return x.windowLevel < y.windowLevel ? NSOrderedAscending : NSOrderedDescending;
        NSUInteger i = [order indexOfObjectIdenticalTo:x], j = [order indexOfObjectIdenticalTo:y];
        return i == j ? NSOrderedSame : i < j ? NSOrderedAscending : NSOrderedDescending;
    }];
    return found;
}

static id<MTLDevice> metal(void) { static id<MTLDevice> d; static dispatch_once_t once; dispatch_once(&once, ^{ d = MTLCreateSystemDefaultDevice(); }); return d; }
static id<MTLCommandQueue> queue(void) { static id<MTLCommandQueue> q; static dispatch_once_t once; dispatch_once(&once, ^{ q = [metal() newCommandQueue]; }); return q; }

static id<MTLTexture> newTexture(size_t w, size_t h, IOSurfaceRef surface) {
    MTLTextureDescriptor *t = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm width:w height:h mipmapped:NO];
    t.usage = MTLTextureUsageRenderTarget | MTLTextureUsageShaderRead;
    t.storageMode = MTLStorageModeShared;
    return surface ? [metal() newTextureWithDescriptor:t iosurface:surface plane:0] : [metal() newTextureWithDescriptor:t];
}

/** Draws [from] over all of [to], as the display does with the canvas of an iPhone mini: each pixel between the four nearest. */
static void stretch(id<MTLTexture> from, id<MTLTexture> to) {
    static id<MTLRenderPipelineState> pipeline; static id<MTLSamplerState> sampler;
    if (!pipeline) {
        NSError *error;
        id<MTLLibrary> l = [metal() newLibraryWithSource:@"#include <metal_stdlib>\nusing namespace metal;"
            "struct V { float4 at [[position]]; float2 of; };"
            "vertex V corner(uint i [[vertex_id]]) { float2 p = float2((i << 1) & 2, i & 2); return { float4(p.x * 2 - 1, 1 - p.y * 2, 0, 1), p }; }"
            "fragment float4 texel(V v [[stage_in]], texture2d<float> t [[texture(0)]], sampler s [[sampler(0)]]) { return t.sample(s, v.of); }" options:nil error:&error];
        MTLRenderPipelineDescriptor *d = [MTLRenderPipelineDescriptor new];
        d.vertexFunction = [l newFunctionWithName:@"corner"]; d.fragmentFunction = [l newFunctionWithName:@"texel"];
        d.colorAttachments[0].pixelFormat = to.pixelFormat;
        pipeline = l ? [metal() newRenderPipelineStateWithDescriptor:d error:&error] : nil;
        if (!pipeline) { NSLog(@"simulator: %@", error); return; }
        MTLSamplerDescriptor *n = [MTLSamplerDescriptor new]; n.minFilter = n.magFilter = MTLSamplerMinMagFilterLinear;
        sampler = [metal() newSamplerStateWithDescriptor:n];
    }
    MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
    pass.colorAttachments[0].texture = to; pass.colorAttachments[0].loadAction = MTLLoadActionDontCare; pass.colorAttachments[0].storeAction = MTLStoreActionStore;
    id<MTLCommandBuffer> b = [queue() commandBuffer];
    id<MTLRenderCommandEncoder> e = [b renderCommandEncoderWithDescriptor:pass];
    [e setRenderPipelineState:pipeline]; [e setFragmentTexture:from atIndex:0]; [e setFragmentSamplerState:sampler atIndex:0];
    [e drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    [e endEncoding]; [b commit];
}

/**
 * The display server of the device, a process there and a queue here: what the app has committed is drawn, and its animations
 * go on, while the app is at work on something else. All that is drawn is drawn there: two renderers at once on the same
 * windows spoil each other's pictures.
 */
static dispatch_queue_t server(void) {
    static dispatch_queue_t q; static dispatch_once_t once;
    dispatch_once(&once, ^{ q = dispatch_queue_create("simulator.display", dispatch_queue_attr_make_with_qos_class(DISPATCH_QUEUE_SERIAL, QOS_CLASS_USER_INTERACTIVE, 0)); });
    return q;
}

/** What a CARenderer draws: the windows, each a layer that hosts the context of the window, as on the display server. */
@interface Compositor : NSObject
@property CGFloat factor;
- (instancetype)initWithTexture:(id<MTLTexture>)texture;
/** Draws [canvas] pixels, stretched over the textures it is given when they have another size. */
- (instancetype)initWithTexture:(id<MTLTexture>)texture canvas:(CGSize)canvas;
- (void)show:(NSArray<NSNumber *> *)ids;
- (BOOL)drawInto:(id<MTLTexture>)texture at:(CFTimeInterval)time force:(BOOL)force;
@end

/**
 * The renderer waits for the GPU each time it changes surfaces, which the glass and the blurs of a screen do dozens of times:
 * nearly 40 ms a frame. The GPU takes the commands of a queue in order, and a buffer of the screen is only drawn into again
 * once the Mac has shown another: while the screen is drawn, nothing needs these waits.
 */
static __thread BOOL drawing;
static void waitLess(void) {
    Class k = [[queue() commandBuffer] class];
    for (NSString *name in @[@"waitUntilScheduled", @"waitUntilCompleted"]) {
        SEL s = NSSelectorFromString(name);
        Method m = class_getInstanceMethod(k, s);
        if (!m) continue;
        void (*wait)(id, SEL) = (void *)method_getImplementation(m);
        IMP new = imp_implementationWithBlock(^(id me) { if (!drawing) wait(me, s); });
        if (!class_addMethod(k, s, new, method_getTypeEncoding(m))) method_setImplementation(m, new);
    }
}

@implementation Compositor { CARenderer *_renderer; CALayer *_root; NSArray<NSNumber *> *_shown; id<MTLTexture> _canvas; }
- (instancetype)initWithTexture:(id<MTLTexture>)texture { return [self initWithTexture:texture canvas:CGSizeMake(texture.width, texture.height)]; }
- (instancetype)initWithTexture:(id<MTLTexture>)texture canvas:(CGSize)canvas {
    self = [super init];
    if (canvas.width != texture.width || canvas.height != texture.height) texture = _canvas = newTexture(canvas.width, canvas.height, NULL);
    CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    _renderer = [CARenderer rendererWithMTLTexture:texture options:@{kCARendererColorSpace: (__bridge id)space, kCARendererMetalCommandQueue: queue()}];
    CGColorSpaceRelease(space);
    _root = [CALayer layer];
    _root.frame = CGRectMake(0, 0, texture.width, texture.height);
    _renderer.layer = _root; _renderer.bounds = _root.frame;
    return self;
}
- (void)show:(NSArray<NSNumber *> *)ids {
    if ([ids isEqual:_shown]) return;
    _shown = ids;
    NSMutableArray *hosts = [NSMutableArray new];
    for (NSNumber *i in ids) {
        CALayer *h = [NSClassFromString(@"CALayerHost") layer];
        [h setValue:i forKey:@"contextId"];
        h.anchorPoint = CGPointZero; h.position = CGPointZero; h.bounds = (CGRect){CGPointZero, size};
        h.transform = CATransform3DMakeScale(_factor, _factor, 1);
        [hosts addObject:h];
    }
    [CATransaction begin]; [CATransaction setDisableActions:YES];
    _root.sublayers = hosts;
    [CATransaction commit];
}
- (BOOL)drawInto:(id<MTLTexture>)texture at:(CFTimeInterval)time force:(BOOL)force {
    [_renderer beginFrameAtTime:time timeStamp:NULL];
    CGRect dirty = _renderer.updateBounds;
    BOOL draws = force || !(CGRectIsNull(dirty) || CGRectIsEmpty(dirty));
    if (draws) {
        [_renderer setDestination:_canvas ?: texture];
        [_renderer addUpdateRect:_renderer.bounds];
        [_renderer render];
    }
    [_renderer endFrame];
    if (draws && _canvas) stretch(_canvas, texture);
    return draws;
}
@end

/** What the GPU has drawn into [texture]. */
static CGImageRef imageOf(id<MTLTexture> texture) {
    size_t w = texture.width, h = texture.height;
    NSMutableData *data = [NSMutableData dataWithLength:w * h * 4];
    [texture getBytes:data.mutableBytes bytesPerRow:w * 4 fromRegion:MTLRegionMake2D(0, 0, w, h) mipmapLevel:0];
    CGDataProviderRef provider = CGDataProviderCreateWithCFData((__bridge CFDataRef)data);
    CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    CGImageRef image = CGImageCreate(w, h, 8, 32, w * 4, space, kCGImageAlphaPremultipliedFirst | kCGBitmapByteOrder32Little, provider, NULL, NO, kCGRenderingIntentDefault);
    CGColorSpaceRelease(space); CGDataProviderRelease(provider);
    return image;
}

/**
 * The image of [contexts], drawn by the GPU as on the screen: by [c], or by a compositor of its own. A new one doesn't have
 * what the screen's went through: the end of an animation of Liquid Glass comes out a few levels off.
 */
static CGImageRef newImage(NSArray<CAContext *> *shown, CGSize pixels, CGFloat factor, Compositor *c) {
    size_t w = round(pixels.width), h = round(pixels.height);
    if (!w || !h) return NULL;
    [CATransaction flush];
    id<MTLTexture> texture = newTexture(w, h, NULL);
    void (^draw)(Compositor *) = ^(Compositor *c) {
        [c show:[shown valueForKey:@"contextId"]];
        [CATransaction flush];
        [c drawInto:texture at:CACurrentMediaTime() force:YES];
    };
    if (!c) { c = [[Compositor alloc] initWithTexture:texture]; c.factor = factor; }
    dispatch_sync(server(), ^{ draw(c); });
    id<MTLCommandBuffer> b = [queue() commandBuffer]; [b commit]; [b waitUntilCompleted];
    return imageOf(texture);
}

/** `drawHierarchy(in:afterScreenUpdates:)`, which asks the display server on a device. */
static BOOL drawHierarchy(UIView *me, CGRect rect) {
    CGContextRef c = UIGraphicsGetCurrentContext();
    UIWindow *w = [me isKindOfClass:UIWindow.class] ? (UIWindow *)me : me.window;
    CAContext *context = w ? contextOf(w) : nil;
    if (!c) return NO;
    if (!context) { [me.layer renderInContext:c]; return YES; }
    CGFloat factor = fabs(CGContextGetCTM(c).a) ?: scale;
    CGRect frame = [me convertRect:me.bounds toView:nil];
    frame.origin.x += w.frame.origin.x; frame.origin.y += w.frame.origin.y;
    CGSize points = CGSizeMake(CGRectGetMaxX(frame), CGRectGetMaxY(frame));
    keepUpright(context);
    CGImageRef image = newImage(@[context], CGSizeMake(points.width * factor, points.height * factor), factor, nil);
    if (!image) return NO;
    CGRect whole = CGRectMake(rect.origin.x - frame.origin.x * rect.size.width / frame.size.width, rect.origin.y - frame.origin.y * rect.size.height / frame.size.height,
        points.width * rect.size.width / frame.size.width, points.height * rect.size.height / frame.size.height);
    CGContextSaveGState(c);
    CGContextClipToRect(c, rect);
    [[UIImage imageWithCGImage:image scale:factor orientation:UIImageOrientationUp] drawInRect:whole];
    CGContextRestoreGState(c);
    CGImageRelease(image);
    return YES;
}

// MARK: - The preview host

/**
 * Nobody looks at the screen of the preview host, which has a window for each preview: it isn't drawn. The host asks for its
 * windows with the two functions below, that don't keep its main thread waiting for the picture.
 */
static BOOL offscreen;

@interface Watch : NSObject { @public Compositor *compositor; id<MTLTexture> texture; NSData *picture; BOOL looking; int64_t looks, same, dirty; } @end
@implementation Watch @end

/**
 * Looks at [w] from the display server, and gives what the looks so far found: how many there were, how many of the last
 * ones saw the same picture, and how many saw something change. A window where nothing changed isn't even drawn.
 */
__attribute__((visibility("default"))) void ComposeSwiftUISimulatorLook(UIWindow *w, int64_t *found) {
    wake();
    static char key;
    Watch *watch = objc_getAssociatedObject(w, &key);
    if (!watch) { watch = [Watch new]; objc_setAssociatedObject(w, &key, watch, OBJC_ASSOCIATION_RETAIN); }
    BOOL looking;
    @synchronized (watch) { found[0] = watch->looks; found[1] = watch->same; found[2] = watch->dirty; looking = watch->looking; watch->looking = YES; }
    if (looking) return;
    CAContext *context = contextOf(w);
    if (!context) { @synchronized (watch) { watch->looking = NO; } return; }
    keepUpright(context);
    [CATransaction flush];
    const CGFloat factor = 0.25;
    size_t width = MAX(1, ceil(w.bounds.size.width * factor)), height = MAX(1, ceil(w.bounds.size.height * factor));
    NSArray *ids = @[@(context.contextId)];
    dispatch_async(server(), ^{ @autoreleasepool {
        BOOL new = watch->texture.width != width || watch->texture.height != height;
        if (new) {
            watch->texture = newTexture(width, height, NULL);
            watch->compositor = [[Compositor alloc] initWithTexture:watch->texture]; watch->compositor.factor = factor;
            [watch->compositor show:ids];
        }
        [CATransaction flush];
        drawing = YES;
        BOOL drawn = [watch->compositor drawInto:watch->texture at:CACurrentMediaTime() force:new];
        drawing = NO;
        void (^seen)(BOOL) = ^(BOOL changed) { @synchronized (watch) { watch->looks++; watch->dirty += drawn; watch->same = changed ? 0 : watch->same + 1; watch->looking = NO; } };
        if (!drawn) return seen(NO);
        id<MTLTexture> texture = watch->texture;
        id<MTLCommandBuffer> b = [queue() commandBuffer];
        [b addCompletedHandler:^(id<MTLCommandBuffer> _) {
            NSMutableData *now = [NSMutableData dataWithLength:width * height * 4];
            [texture getBytes:now.mutableBytes bytesPerRow:width * 4 fromRegion:MTLRegionMake2D(0, 0, width, height) mipmapLevel:0];
            BOOL changed = ![now isEqual:watch->picture];
            watch->picture = now;
            seen(changed);
        }];
        [b commit];
    } });
}

/**
 * Gives the picture of [w] to [then], on a thread of its own, if it changed since the last call; or in any case with [force].
 * A live preview is followed so: nothing is drawn or compressed for a window that stands still.
 */
__attribute__((visibility("default"))) void ComposeSwiftUISimulatorFollow(UIWindow *w, double factor, BOOL force, void (^then)(CGImageRef)) {
    static char key; static _Atomic int going;
    wake();
    CAContext *context = contextOf(w);
    // Two pictures at once at most: a viewer that is slower misses some.
    if (!context || going >= 2) return;
    Watch *watch = objc_getAssociatedObject(w, &key);
    if (!watch) { watch = [Watch new]; objc_setAssociatedObject(w, &key, watch, OBJC_ASSOCIATION_RETAIN); }
    keepUpright(context);
    [CATransaction flush];
    NSArray *ids = @[@(context.contextId)];
    CGSize s = w.bounds.size;
    going++;
    dispatch_async(server(), ^{ @autoreleasepool {
        size_t width = MAX(1, ceil(s.width * factor)), height = MAX(1, ceil(s.height * factor));
        BOOL new = !watch->compositor || watch->texture.width != width || watch->texture.height != height;
        // The first texture stays the one of the compositor: each picture has its own, read while the next is drawn.
        id<MTLTexture> texture = newTexture(width, height, NULL);
        if (new) {
            watch->texture = texture;
            watch->compositor = [[Compositor alloc] initWithTexture:texture]; watch->compositor.factor = factor;
            [watch->compositor show:ids];
        }
        [CATransaction flush];
        drawing = YES;
        BOOL drawn = [watch->compositor drawInto:texture at:CACurrentMediaTime() force:new || force];
        drawing = NO;
        if (!drawn) { going--; return; }
        id<MTLCommandBuffer> b = [queue() commandBuffer];
        [b addCompletedHandler:^(id<MTLCommandBuffer> _) {
            dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INTERACTIVE, 0), ^{ @autoreleasepool {
                CGImageRef image = imageOf(texture);
                then(image);
                CGImageRelease(image);
                going--;
            } });
        }];
        [b commit];
    } });
}

/** Draws [w], with [factor] pixels to a point, and gives its picture to [then] on a thread of its own. */
__attribute__((visibility("default"))) void ComposeSwiftUISimulatorDraw(UIWindow *w, double factor, void (^then)(CGImageRef)) {
    CAContext *context = contextOf(w);
    if (!context) return then(NULL);
    keepUpright(context);
    [CATransaction flush];
    NSArray *ids = @[@(context.contextId)];
    CGSize s = w.bounds.size;
    dispatch_async(server(), ^{ @autoreleasepool {
        id<MTLTexture> texture = newTexture(MAX(1, ceil(s.width * factor)), MAX(1, ceil(s.height * factor)), NULL);
        Compositor *c = [[Compositor alloc] initWithTexture:texture]; c.factor = factor;
        [c show:ids];
        [CATransaction flush];
        drawing = YES;
        [c drawInto:texture at:CACurrentMediaTime() force:YES];
        drawing = NO;
        id<MTLCommandBuffer> b = [queue() commandBuffer];
        [b addCompletedHandler:^(id<MTLCommandBuffer> _) {
            dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{ @autoreleasepool {
                CGImageRef image = imageOf(texture);
                then(image);
                CGImageRelease(image);
            } });
        }];
        [b commit];
    } });
}

// MARK: - The display server

static Compositor *screen;
static id<MTLTexture> buffers[3];
static IOSurfaceRef surfaces[3];
// Those of the display server: only its queue touches them.
static BOOL busy[3], stale;
static _Atomic BOOL unmeasured;
/**
 * What is under the status bar is measured by drawing it once more, after which the renderer of the screen takes everything
 * for new, and draws it again: such an [echo] asks for no measure of its own, or a still screen would be drawn for ever.
 * It could hide a change that came at the same time: a last measure follows, at [confirm].
 */
static _Atomic BOOL echo;
static _Atomic double confirm;
/** The contexts of the windows the display server was last told of. */
static NSArray<NSNumber *> *windows;

static void shown(int64_t index) { dispatch_async(server(), ^{ busy[index] = NO; }); }

/** The buffers of the screen, shared with the Mac, which shows them. */
static void makeScreen(void) {
    BOOL wide = size.width > size.height;
    size_t w = wide ? panel.height : panel.width, h = wide ? panel.width : panel.height;
    xpc_object_t m = message("screen", NULL), list = xpc_array_create(NULL, 0);
    NSMutableArray<id<MTLTexture>> *made = [NSMutableArray new];
    for (int i = 0; i < 3; i++) {
        if (surfaces[i]) CFRelease(surfaces[i]);
        surfaces[i] = IOSurfaceCreate((__bridge CFDictionaryRef)@{@"IOSurfaceWidth": @(w), @"IOSurfaceHeight": @(h), @"IOSurfaceBytesPerElement": @4, @"IOSurfacePixelFormat": @((uint32_t)'BGRA')});
        if (!surfaces[i]) { NSLog(@"simulator: no IOSurface"); return; }
        [made addObject:newTexture(w, h, surfaces[i])];
        xpc_array_append_value(list, surfaceObject(surfaces[i]));
    }
    xpc_dictionary_set_value(m, "surfaces", list);
    xpc_dictionary_set_int64(m, "orientation", orientation); xpc_dictionary_set_int64(m, "fold", fold);
    xpc_dictionary_set_double(m, "width", size.width); xpc_dictionary_set_double(m, "height", size.height); xpc_dictionary_set_double(m, "scale", scale);
    dispatch_sync(server(), ^{
        // The frames of the old screen are on their way before the new one is.
        xpc_connection_send_message(mac(), m);
        for (int i = 0; i < 3; i++) { buffers[i] = made[i]; busy[i] = NO; }
        screen = [[Compositor alloc] initWithTexture:buffers[0] canvas:CGSizeMake(size.width * scale, size.height * scale)];
        screen.factor = scale;
        [CATransaction flush];
        stale = YES;
    });
    windows = nil;
}

static UIUpdateLink *cycle;

/**
 * The scroll views read the time of UIKit's update cycle, which only runs when something asks for it: outside of it a
 * scroll caught in its course stops there. Their links fire in the cycle, which runs as long as they have one.
 */
static BOOL turnScrolls(BOOL fire) {
    NSArray *now; @synchronized (SimulatorDisplayLink.class) { now = links.copy; }
    BOOL any = NO;
    for (SimulatorDisplayLink *l in now) if (l.scrolls) { any = YES; if (fire) [l turn]; }
    return any;
}
static void runCycle(void) {
    if (!cycle) {
        cycle = [UIUpdateLink updateLinkForWindowScene:theScene];
        [cycle addActionToPhase:UIUpdateActionPhase.beforeCADisplayLinkDispatch handler:^(UIUpdateLink *l, UIUpdateInfo *info) { turnScrolls(YES); }];
        cycle.enabled = YES;
    }
    BOOL any = turnScrolls(NO);
    if (cycle.requiresContinuousUpdates != any) cycle.requiresContinuousUpdates = any;
}

static CFTimeInterval drawnAt;

/** One frame of the display server: the screen is drawn if something changed. */
static void drawScreen(void) {
    drawnAt = CACurrentMediaTime();
    int i = 0; while (i < 3 && busy[i]) i++;
    if (i == 3 || !screen) return;
    drawing = YES;
    BOOL drawn = [screen drawInto:buffers[i] at:CACurrentMediaTime() force:stale];
    drawing = NO;
    if (!drawn) return;
    stale = NO; busy[i] = YES;
    static BOOL confirmed;
    if (!echo) { unmeasured = YES; confirmed = NO; confirm = 0; }
    else if (!confirmed) { confirmed = YES; confirm = CACurrentMediaTime() + 1; }
    echo = NO;
    id<MTLCommandBuffer> b = [queue() commandBuffer];
    [b addCompletedHandler:^(id<MTLCommandBuffer> _) {
        xpc_object_t m = message("frame", NULL); xpc_dictionary_set_int64(m, "index", i);
        xpc_connection_send_message(mac(), m);
    }];
    [b commit];
}

static void startDisplay(void) {
    waitLess();
    static dispatch_source_t timer;
    timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, DISPATCH_TIMER_STRICT, server());
    dispatch_source_set_timer(timer, DISPATCH_TIME_NOW, NSEC_PER_SEC / 60, 0);
    // Right after each frame of the app, see [tick]; and by itself when the app is at work on something else.
    dispatch_source_set_event_handler(timer, ^{ if (CACurrentMediaTime() - drawnAt > 1.5 / 60) drawScreen(); });
    dispatch_resume(timer);
}

static NSTimer *frameTimer;
static _Atomic double awake;

/** The frames of an app nobody looks at only go on as long as someone needs them. */
static void wake(void) {
    if (!offscreen) return;
    double now = CACurrentMediaTime();
    BOOL asleep = now > awake;
    awake = now + 1;
    if (asleep) dispatch_async(dispatch_get_main_queue(), ^{ frameTimer.fireDate = NSDate.date; });
}

/** One frame of the app: the display links fire, the layers are committed. */
static void tick(void) {
    frameTime = CACurrentMediaTime();
    NSArray *now; @synchronized (SimulatorDisplayLink.class) { now = links.copy; }
    for (SimulatorDisplayLink *l in now) if (!l.scrolls) [l turn];
    runCycle();
    if (offscreen) {
        [CATransaction flush];
        for (SimulatorDisplayLink *l in now) if (l.active) { wake(); break; }
        if (CACurrentMediaTime() > awake) frameTimer.fireDate = [NSDate dateWithTimeIntervalSinceNow:0.5];
        return;
    }
    static int count; if (count++ % 10 == 0) { if (unmeasured || (confirm && CACurrentMediaTime() > confirm)) { unmeasured = NO; confirm = 0; measureLuma(); } updateStatusBar(); }
    NSArray *ids = [visibleContexts() valueForKey:@"contextId"];
    [CATransaction flush];
    BOOL same = [ids isEqual:windows];
    windows = ids;
    dispatch_async(server(), ^{ if (!same) { [screen show:ids]; [CATransaction flush]; } drawScreen(); });
}

// MARK: - Fingers and keys

static void *symbol(const char *library, const char *name) { return dlsym(dlopen(library, RTLD_NOW), name); }

/** A finger event, enqueued in UIKit as the event server does on a device (the technique of Lyft's Hammer). */
static void touch(NSString *phase, CGPoint p) {
    static const char *io = "/System/Library/Frameworks/IOKit.framework/IOKit", *bb = "/System/Library/PrivateFrameworks/BackBoardServices.framework/BackBoardServices";
    CFTypeRef (*hand)(CFAllocatorRef, uint64_t, uint32_t, uint32_t, uint32_t, uint32_t, uint32_t, double, double, double, double, double, bool, bool, uint32_t) = symbol(io, "IOHIDEventCreateDigitizerEvent");
    CFTypeRef (*finger)(CFAllocatorRef, uint64_t, uint32_t, uint32_t, uint32_t, double, double, double, double, double, double, double, double, double, double, bool, bool, uint32_t) = symbol(io, "IOHIDEventCreateDigitizerFingerEventWithQuality");
    void (*set)(CFTypeRef, uint32_t, long, uint32_t) = symbol(io, "IOHIDEventSetIntegerValueWithOptions");
    void (*append)(CFTypeRef, CFTypeRef, uint32_t) = symbol(io, "IOHIDEventAppendEvent");
    void (*sender)(CFTypeRef, uint64_t) = symbol(io, "IOHIDEventSetSenderID");
    void (*info)(CFTypeRef, uint32_t, uint8_t, uint8_t, CFStringRef, double, float) = symbol(bb, "BKSHIDEventSetDigitizerInfo");
    static UIWindow *target; // The window under the finger when it went down.
    if ([phase isEqual:@"down"]) {
        target = nil;
        for (CAContext *c in visibleContexts().reverseObjectEnumerator) {
            UIWindow *w = windowOf(c);
            if ([w hitTest:[w convertPoint:p fromWindow:nil] withEvent:nil]) { target = w; break; }
        }
    }
    if (getenv("COMPOSE_SWIFTUI_SIMULATOR_DEBUG")) NSLog(@"touch %@ %@ in %@", phase, NSStringFromCGPoint(p), target.class);
    if (!target) return;
    BOOL touching = ![phase isEqual:@"up"];
    uint32_t mask = [phase isEqual:@"move"] ? 4 : 3, options = 0xF0000000, integrated = 11 << 16 | 25;
    uint64_t now = mach_absolute_time();
    CFTypeRef e = hand(NULL, now, 3, 0, 0, mask, 0, 0, 0, 0, 0, 0, touching, touching, 0);
    set(e, integrated, 1, options); set(e, 4, 1, options);
    CFTypeRef f = finger(NULL, now, 1, 2, mask, p.x, p.y, 0, 0, 0, 5, 5, 1, 1, 1, touching, touching, 0);
    set(f, integrated, 1, options);
    append(e, f, 0); CFRelease(f);
    sender(e, 0x100000042);
    info(e, contextOf(target).contextId, 0, 0, NULL, 0, 0);
    SEND(void, CFTypeRef)(UIApplication.sharedApplication, SEL_("_enqueueHIDEvent:"), e);
    CFRelease(e);
}

static __weak UIResponder *responder;
@interface UIResponder (SimulatorDevice) @end
@implementation UIResponder (SimulatorDevice)
- (void)simulatorReportFirstResponder:(id)sender { responder = self; }
@end

static id<UIKeyInput> focused(void) {
    responder = nil;
    [UIApplication.sharedApplication sendAction:@selector(simulatorReportFirstResponder:) to:nil from:nil forEvent:nil];
    return [responder conformsToProtocol:@protocol(UIKeyInput)] ? (id<UIKeyInput>)responder : nil;
}

/** The width class of the apps: an iPhone turned on its side is only wide from 414 points, whatever its length. */
static UIUserInterfaceSizeClass width(void) {
    if (fold) return fold == OPEN ? UIUserInterfaceSizeClassRegular : UIUserInterfaceSizeClassCompact;
    return idiom == UIUserInterfaceIdiomPhone && (size.width < size.height || size.height < 414) ? UIUserInterfaceSizeClassCompact : UIUserInterfaceSizeClassRegular;
}

/** The traits the device gives the apps. */
static void traits(id<UIMutableTraits> o) {
    BOOL phone = idiom == UIUserInterfaceIdiomPhone, wide = size.width > size.height;
    o.displayScale = scale;
    o.userInterfaceIdiom = idiom;
    o.horizontalSizeClass = width();
    if (category) o.preferredContentSizeCategory = category;
    o.verticalSizeClass = phone && wide && fold != OPEN ? UIUserInterfaceSizeClassCompact : UIUserInterfaceSizeClassRegular;
    o.userInterfaceStyle = style;
    o.displayGamut = UIDisplayGamutP3;
    o.activeAppearance = UIUserInterfaceActiveAppearanceActive;
    Class shape = NSClassFromString(@"UITraitDisplayCornerRadius"); // private, and what the sheets are concentric with
    if (shape) [o setCGFloatValue:corners forTrait:(UICGFloatTrait)shape];
    NSDictionary<NSString *, NSNumber *> *others = @{@"SBUISecureRenderingStateTrait": @0, @"_UITraitInterfaceProtectionState": @0, @"_UITraitSceneUserResizability": phone ? @1 : @2, @"_UITraitWindowSceneInterfaceOrientationBehavior": phone ? @1 : @2};
    for (NSString *k in others) { Class c = NSClassFromString(k); if (c) [o setNSIntegerValue:others[k].integerValue forTrait:(UINSIntegerTrait)c]; }
    // The size SpringBoard gives the bars. They have nothing to line up with: a window that fills an iPad hides its controls.
    Class place = NSClassFromString(@"_UITraitSceneBarPosition"), position = NSClassFromString(@"_UISceneBarResolvedPosition");
    if (place && position) [o setObject:SEND(id, UIEdgeInsets, NSInteger, NSInteger)([position alloc], SEL_("initWithAlignmentInsets:topBarSizeClass:bottomBarSizeClass:"), UIEdgeInsetsMake(INFINITY, INFINITY, INFINITY, INFINITY), 1, phone && !wide ? 2 : 1) forTrait:(UIObjectTrait)place];
}

static void dress(void) { traits(theScene.traitOverrides); }

/** What the device keeps of the screen, held in the orientation [o]. */
static UIEdgeInsets areas(UIInterfaceOrientation o) {
    BOOL landscape = UIInterfaceOrientationIsLandscape(o);
    // The measures of the simulator of iOS 27.1, published by developers: https://safearea.info/iphone-duo
    if (fold == OPEN) return landscape ? UIEdgeInsetsMake(0, 0, 34, 84) : UIEdgeInsetsMake(82, 0, 34, 0);
    if (fold) return o == UIInterfaceOrientationLandscapeRight ? UIEdgeInsetsMake(0, 84, 34, 0) : UIEdgeInsetsMake(0, 0, 34, 84);
    static UIEdgeInsets portrait; static dispatch_once_t once; dispatch_once(&once, ^{ portrait = insets; });
    return !landscape || idiom == UIUserInterfaceIdiomPad ? portrait : portrait.bottom == 0 ? UIEdgeInsetsZero : UIEdgeInsetsMake(0, portrait.top, 20, portrait.top);
}

/** The safe areas changed: UIKit reads them again. */
static void remeasure(void) {
    for (UIWindow *w in allWindows()) if ([w respondsToSelector:SEL_("_sceneSettingsSafeAreaInsetsDidChange")]) SEND(void)(w, SEL_("_sceneSettingsSafeAreaInsetsDidChange"));
}

/** The orientations the app and the view controller on screen accept. */
static UIInterfaceOrientationMask accepted(void) {
    UIApplication *app = UIApplication.sharedApplication;
    UIWindow *key = theScene.keyWindow ?: theScene.windows.firstObject;
    UIInterfaceOrientationMask all = [app.delegate respondsToSelector:@selector(application:supportedInterfaceOrientationsForWindow:)] ? [app.delegate application:app supportedInterfaceOrientationsForWindow:key] : [app supportedInterfaceOrientationsForWindow:key];
    UIViewController *c = key.rootViewController;
    while (c.presentedViewController && !c.presentedViewController.isBeingDismissed && c.presentedViewController.modalPresentationStyle == UIModalPresentationFullScreen) c = c.presentedViewController;
    return c ? all & c.supportedInterfaceOrientations : all;
}

/** The screen has become [new] points large, held in the orientation [o]. */
static void resize(CGSize new, UIInterfaceOrientation o) {
    CGSize old = size;
    size = new; orientation = o;
    insets = areas(o);
    dress();
    if ([theScene respondsToSelector:SEL_("_computeMetrics:")]) SEND(void, BOOL)(theScene, SEL_("_computeMetrics:"), NO);
    for (CAContext *c in contexts) {
        UIWindow *w = windowOf(c);
        if (!w) continue;
        // UIKit turns its windows as it does on a device: with the callbacks, and the animation.
        if ([theScene.windows containsObject:w] && [w respondsToSelector:SEL_("_updateToInterfaceOrientation:duration:force:")])
            [UIView animateWithDuration:0.3 animations:^{ SEND(void, NSInteger, double, BOOL)(w, SEL_("_updateToInterfaceOrientation:duration:force:"), orientation, 0.3, NO); }];
        if (CGSizeEqualToSize(w.frame.size, old)) w.frame = (CGRect){CGPointZero, size};
    }
    remeasure();
    makeScreen();
}

static void rotate(UIInterfaceOrientation o) {
    BOOL landscape = UIInterfaceOrientationIsLandscape(o);
    if (o == orientation || !(accepted() & (landscape ? UIInterfaceOrientationMaskLandscapeRight | UIInterfaceOrientationMaskLandscapeLeft : UIInterfaceOrientationMaskPortrait))) return;
    resize(landscape == size.width > size.height ? size : CGSizeMake(size.height, size.width), o);
}

/** The orientation once turned by a quarter: a device held upside down leaves the app as it was. */
static UIInterfaceOrientation turned(BOOL left) {
    // Turned to the left, the top of the device is on the left: "landscape right" for UIKit.
    UIInterfaceOrientation side = left ? UIInterfaceOrientationLandscapeRight : UIInterfaceOrientationLandscapeLeft;
    return UIInterfaceOrientationIsLandscape(orientation) ? UIInterfaceOrientationPortrait : side;
}

/** Opens or closes a device that folds: another screen, with its own corners, and its camera on the outer one only. */
static void unfold(BOOL open) {
    if (!fold || open == (fold == OPEN)) return;
    fold = open ? OPEN : FOLDED;
    corners = open ? 55 : 59;
    sensors = open ? CGRectZero : CGRectMake(399 + 2 / 3.0, 29 + 1 / 3.0, 37, 37);
    panel = open ? CGSizeMake(2007, 2853) : CGSizeMake(1398, 2034);
    // The outer screen is upright where the inner one is wide.
    resize(open ? CGSizeMake(951, 669) : CGSizeMake(466, 678), open ? UIInterfaceOrientationLandscapeRight : UIInterfaceOrientationPortrait);
}

/** What the menu of the Simulator tells UIKit, by the same notifications. */
static void notify(const char *name, int64_t state) {
    int token = 0;
    if (notify_register_check(name, &token) == NOTIFY_STATUS_OK) { notify_set_state(token, state); notify_post(name); notify_cancel(token); }
}

// MARK: - What is on the screen, in words

static BOOL describing; // the app keeps its accessibility tree: only once it is asked for, it has a cost

static void keepElements(void) {
    describing = YES;
    void *ax = dlopen("/usr/lib/libAccessibility.dylib", RTLD_NOW);
    for (NSString *name in @[@"_AXSApplicationAccessibilitySetEnabled", @"_AXSSetAutomationEnabled"]) {
        void (*enable)(int) = dlsym(ax, name.UTF8String);
        if (enable) enable(1);
    }
}

static NSString *words(id s) {
    if ([s isKindOfClass:NSAttributedString.class]) s = [s string];
    return [s isKindOfClass:NSString.class] && [s length] ? s : nil;
}

static NSArray *parts(id e) {
    // The bars answer with elements that have no place on the screen: their views do.
    if ([e isKindOfClass:UINavigationBar.class] || [e isKindOfClass:UITabBar.class] || [e isKindOfClass:UIToolbar.class]) return [e subviews];
    NSArray *all = [e accessibilityElements];
    if (all.count) return all;
    NSInteger n = [e isKindOfClass:UIView.class] ? NSNotFound : [e accessibilityElementCount];
    if (n != NSNotFound && n > 0) {
        NSMutableArray *list = [NSMutableArray new];
        for (NSInteger i = 0; i < n; i++) { id x = [e accessibilityElementAtIndex:i]; if (x) [list addObject:x]; }
        return list;
    }
    return [e isKindOfClass:UIView.class] ? [e subviews] : @[];
}

/** The kind of an element, named as XCTest does. */
static NSString *typeOf(id e, UIAccessibilityTraits t) {
    if ([e isKindOfClass:UITextField.class]) return [e isSecureTextEntry] ? @"SecureTextField" : t & UIAccessibilityTraitSearchField ? @"SearchField" : @"TextField";
    if ([e isKindOfClass:UITextView.class]) return @"TextView";
    if ([e isKindOfClass:UISwitch.class] || t & (1ull << 53)) return @"Switch"; // UIAccessibilityTraitToggleButton
    if (t & UIAccessibilityTraitSearchField) return @"SearchField";
    if (t & (1ull << 18)) return @"TextField"; // the text entry of UIKit
    if (t & UIAccessibilityTraitAdjustable) return @"Slider";
    if (t & UIAccessibilityTraitLink) return @"Link";
    if (t & UIAccessibilityTraitButton) return @"Button";
    if (t & UIAccessibilityTraitImage) return @"Image";
    if (t & (UIAccessibilityTraitStaticText | UIAccessibilityTraitHeader)) return @"StaticText";
    return @"Other";
}

/** The containers worth a line of their own. */
static NSString *containerOf(id e) {
    if ([e isKindOfClass:UINavigationBar.class]) return @"NavigationBar";
    if ([e isKindOfClass:UITabBar.class]) return @"TabBar";
    if ([e isKindOfClass:UIToolbar.class]) return @"Toolbar";
    if ([e isKindOfClass:UIScrollView.class] && ![e isKindOfClass:UITextView.class]) return @"ScrollView";
    return nil;
}

static BOOL concealed(id e) {
    return ([e isKindOfClass:UIView.class] && ([e isHidden] || [e alpha] < 0.01))
        || ([e respondsToSelector:@selector(accessibilityElementsHidden)] && [e accessibilityElementsHidden]);
}

/** Adds the elements of `e` that are in `clip`, what the screen and the scroll views around show, with the part of them in it. */
static void describe(id e, CGRect clip, NSInteger parent, int depth, NSMutableArray *to, NSHashTable *seen) {
    if (depth > 60 || to.count > 1500 || [seen containsObject:e]) return;
    [seen addObject:e];
    if (concealed(e)) return;
    BOOL leaf = [e isAccessibilityElement];
    NSString *type = leaf ? nil : containerOf(e);
    CGRect r = leaf || !type ? [e accessibilityFrame] : [e convertRect:[e bounds] toView:nil];
    if (leaf || type) {
        // Its middle is where it is tapped: only what is seen of it counts.
        r = CGRectIsInfinite(r) ? CGRectNull : CGRectIntersection(r, clip);
        if (CGRectIsNull(r) || r.size.width < 1 || r.size.height < 1) { if (leaf) return; type = nil; }
    }
    if (leaf || type) {
        UIAccessibilityTraits t = [e accessibilityTraits];
        NSMutableDictionary *n = [@{
            @"index": @(to.count), @"depth": @(parent < 0 ? 0 : [to[parent][@"depth"] intValue] + 1), @"type": type ?: typeOf(e, t),
            @"rect": @{@"x": @(round(r.origin.x)), @"y": @(round(r.origin.y)), @"width": @(round(r.size.width)), @"height": @(round(r.size.height))},
        } mutableCopy];
        if (parent >= 0) n[@"parentIndex"] = @(parent);
        if (leaf) {
            n[@"label"] = words([e accessibilityLabel]); n[@"value"] = words([e accessibilityValue]);
            n[@"enabled"] = t & UIAccessibilityTraitNotEnabled ? @NO : @YES; n[@"hittable"] = @YES;
            if (t & UIAccessibilityTraitSelected) n[@"selected"] = @YES;
            if (t & UIAccessibilityTraitHeader) n[@"heading"] = @YES;
            if ([n[@"type"] isEqual:@"Switch"]) n[@"checked"] = @([n[@"value"] isEqual:@"1"]);
            if ([n[@"type"] hasSuffix:@"Field"] || [n[@"type"] isEqual:@"TextView"]) n[@"editable"] = @YES;
            if ([e isKindOfClass:UITextField.class]) n[@"placeholder"] = words([e placeholder]);
            if ([e isKindOfClass:UIResponder.class] && [e isFirstResponder]) n[@"focused"] = @YES;
        } else if ([e isKindOfClass:UIScrollView.class]) {
            UIScrollView *s = e; UIEdgeInsets i = s.adjustedContentInset;
            if (s.contentOffset.y > 1 - i.top) n[@"hiddenContentAbove"] = @YES;
            if (s.contentOffset.y + s.bounds.size.height - i.bottom < s.contentSize.height - 1) n[@"hiddenContentBelow"] = @YES;
            n[@"scrollable"] = @YES;
        }
        if ([e respondsToSelector:@selector(accessibilityIdentifier)]) n[@"identifier"] = words([e accessibilityIdentifier]);
        if ([n[@"identifier"] isEqual:@"BackButton"]) { n[@"type"] = @"Button"; n[@"label"] = n[@"label"] ?: @"Back"; }
        parent = to.count;
        [to addObject:n];
        if (leaf) return;
    }
    if ([e isKindOfClass:UIScrollView.class]) clip = CGRectIntersection(clip, [e convertRect:[e bounds] toView:nil]);
    NSArray *all = parts(e);
    // What is modal hides what is beside it.
    for (id x in all.reverseObjectEnumerator) if ([x respondsToSelector:@selector(accessibilityViewIsModal)] && [x accessibilityViewIsModal] && !concealed(x)) { all = @[x]; break; }
    for (id x in all) describe(x, clip, parent, depth + 1, to, seen);
}

/** Sends the elements on the screen, those of the accessibility of the app, as JSON with the `asked` of who wants them. */
static void sendTree(NSString *asked) {
    if (!describing) {
        keepElements();
        // SwiftUI makes its elements once it knows.
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 500 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{ sendTree(asked); });
        return;
    }
    NSDictionary *info = NSBundle.mainBundle.infoDictionary;
    NSMutableArray *all = [NSMutableArray arrayWithObject:[@{
        @"index": @0, @"depth": @0, @"type": @"Application", @"label": info[@"CFBundleDisplayName"] ?: info[@"CFBundleName"] ?: @"",
        @"rect": @{@"x": @0, @"y": @0, @"width": @(size.width), @"height": @(size.height)}, @"enabled": @YES,
    } mutableCopy]];
    NSHashTable *seen = [NSHashTable hashTableWithOptions:NSPointerFunctionsObjectPointerPersonality];
    if (away == UIApplicationStateActive) for (CAContext *c in visibleContexts()) {
        UIWindow *w = windowOf(c);
        if (!w || [w isKindOfClass:NSClassFromString(@"SimulatorStatusBarWindow")]) continue;
        UIViewController *top = w.rootViewController;
        while (top.presentedViewController && !top.presentedViewController.isBeingDismissed) top = top.presentedViewController;
        describe(top != w.rootViewController && top.viewIfLoaded.window == w ? top.view : w, (CGRect){CGPointZero, size}, 0, 0, all, seen);
    }
    NSData *json = [NSJSONSerialization dataWithJSONObject:@{
        @"id": asked, @"app": all[0][@"label"], @"bundle": NSBundle.mainBundle.bundleIdentifier ?: @"", @"active": away == UIApplicationStateActive ? @YES : @NO, @"nodes": all,
    } options:0 error:nil];
    xpc_object_t r = message("tree", NULL);
    xpc_dictionary_set_data(r, "json", json.bytes, json.length);
    xpc_connection_send_message(mac(), r);
}

static void received(xpc_object_t m) {
    const char *kind = xpc_dictionary_get_string(m, "kind"), *name = xpc_dictionary_get_string(m, "name");
    if (!kind) return;
    NSString *k = @(kind), *text = name ? @(name) : @"";
    if ([k isEqual:@"touch"]) touch(text, CGPointMake(xpc_dictionary_get_double(m, "x"), xpc_dictionary_get_double(m, "y")));
    else if ([k isEqual:@"text"]) [focused() insertText:text];
    else if ([k isEqual:@"backspace"]) [focused() deleteBackward];
    else if ([k isEqual:@"style"]) { style = [text isEqual:@"dark"] ? UIUserInterfaceStyleDark : UIUserInterfaceStyleLight; dress(); }
    else if ([k isEqual:@"rotate"]) {
        BOOL wide = size.width > size.height;
        if ([text isEqual:@"left"] || [text isEqual:@"right"]) rotate(turned([text isEqual:@"left"]));
        else if (!text.length || wide != [text isEqual:@"landscape"]) rotate(turned(YES));
    }
    else if ([k isEqual:@"fold"]) unfold([text isEqual:@"open"] || (!text.length && fold == FOLDED));
    else if ([k isEqual:@"textsize"]) {
        category = [@"UICTContentSizeCategory" stringByAppendingString:text];
        dress();
        [NSNotificationCenter.defaultCenter postNotificationName:UIContentSizeCategoryDidChangeNotification object:UIApplication.sharedApplication userInfo:@{UIContentSizeCategoryNewValueKey: category}];
    }
    else if ([k isEqual:@"slow"]) notify("com.apple.UIKit.SimulatorSlowMotionAnimationState", [text isEqual:@"on"]);
    else if ([k isEqual:@"shake"]) notify("com.apple.UIKit.SimulatorShake", 0);
    else if ([k isEqual:@"home"]) { if (away == UIApplicationStateActive) leave(NO); }
    else if ([k isEqual:@"back"]) { if (away != UIApplicationStateActive) come(); }
    else if ([k isEqual:@"open"]) {
        NSURL *url = [NSURL URLWithString:text];
        if (url) [UIApplication.sharedApplication.delegate application:UIApplication.sharedApplication openURL:url options:@{}];
    } else if ([k isEqual:@"tree"]) {
        sendTree(text);
    } else if ([k isEqual:@"leave"]) {
        leave(YES);
    } else if ([k isEqual:@"windows"]) {
        for (CAContext *c in visibleContexts()) NSLog(@"context %u %@", c.contextId, SEND(id)(windowOf(c), SEL_("recursiveDescription")));
        NSLog(@"display links %@", links);
    } else if ([k isEqual:@"screenshot"]) {
        CGImageRef i = newImage(visibleContexts(), CGSizeMake(buffers[0].width, buffers[0].height), scale, screen);
        BOOL ok = [UIImagePNGRepresentation([UIImage imageWithCGImage:i]) writeToFile:text atomically:YES];
        CGImageRelease(i);
        xpc_object_t r = message("screenshot", name); xpc_dictionary_set_bool(r, "ok", ok); xpc_connection_send_message(mac(), r);
    }
}

// MARK: - The status bar

/** The window of the status bar, which SpringBoard draws over the apps: the app doesn't see it. */
@interface SimulatorStatusBarWindow : UIWindow
@end
@implementation SimulatorStatusBarWindow
- (UIView *)hitTest:(CGPoint)point withEvent:(UIEvent *)event { return nil; }
- (BOOL)canBecomeKeyWindow { return NO; }
- (BOOL)_canAffectStatusBarAppearance { return NO; }
@end

@interface NSObject (StatusBar)
- (instancetype)initWithStyle:(NSInteger)style;
- (void)updateWithData:(id)data;
- (void)setForegroundColor:(UIColor *)color;
@end

static SimulatorStatusBarWindow *statusWindow;

/** The controller that decides [what] of the status bar, as UIKit asks: from the root, through what it presents. */
static UIViewController *decides(SEL what) {
    UIViewController *c = nil;
    for (UIWindow *w in theScene.windows) if (w.isKeyWindow || !c) c = w.rootViewController;
    for (;;) {
        UIViewController *p = c.presentedViewController, *n = nil;
        if (p && !p.beingDismissed && (p.modalPresentationStyle == UIModalPresentationFullScreen || p.modalPresentationCapturesStatusBarAppearance)) n = p;
        if (!n) n = ((UIViewController *(*)(id, SEL))objc_msgSend)(c, what);
        if (!n || n == c) return c;
        c = n;
    }
}

/** An entry of the data of the status bar, which has no setter: SpringBoard decodes them. */
static id entry(NSString *kind, NSDictionary *values) {
    id e = [NSClassFromString([NSString stringWithFormat:@"STStatusBarData%@Entry", kind]) new];
    for (NSString *k in values) @try { [e setValue:values[k] forKey:k]; } @catch (NSException *x) { fprintf(stderr, "status bar: no %s in %s\n", k.UTF8String, kind.UTF8String); }
    return e;
}

static UILabel *labelOf(UIView *view, NSString *text) {
    if ([view isKindOfClass:UILabel.class] && [((UILabel *)view).text isEqual:text]) return (UILabel *)view;
    for (UIView *v in view.subviews) { UILabel *l = labelOf(v, text); if (l) return l; }
    return nil;
}

static UIView *statusBar; static UILabel *appLabel; static BOOL followsLuma; static NSArray<UIView *> *lumaViews;

static void findLumaViews(UIView *view, NSMutableArray *into) {
    if ([view isKindOfClass:NSClassFromString(@"_UILumaTrackingBackdropView")]) [into addObject:view];
    for (UIView *v in view.subviews) findLumaViews(v, into);
}

/** The colour the bar gave the text that reads [text]. */
static void followInk(NSString *text) {
    UIColor *c = appLabel ? labelOf(statusBar, text).textColor : nil;
    if (c && ![c isEqual:appLabel.textColor]) appLabel.textColor = c;
}

/** Tells [then], later and on the main thread, how light the app is in each of [places], drawn without the bar, a pixel for a point: nil when nothing of it is drawn yet. */
static void lumasOf(NSArray<NSValue *> *places, void (^then)(NSArray<NSNumber *> *)) {
    static Compositor *under; static id<MTLTexture> texture;
    size_t w = ceil(size.width), h = 0;
    for (NSValue *v in places) h = MAX(h, (size_t)ceil(MIN(CGRectGetMaxY(v.CGRectValue), size.height)));
    if (!w || !h) { then(nil); return; }
    if (texture.width != w || texture.height != h) { texture = newTexture(w, h, NULL); under = [[Compositor alloc] initWithTexture:texture]; under.factor = 1; }
    NSMutableArray *contexts = visibleContexts().mutableCopy; CAContext *own = contextOf(statusWindow); if (own) [contexts removeObject:own];
    NSArray *ids = [contexts valueForKey:@"contextId"];
    // The app goes on meanwhile: it may be in the middle of an animation.
    dispatch_async(server(), ^{
        [under show:ids];
        [CATransaction flush];
        drawing = YES;
        [under drawInto:texture at:CACurrentMediaTime() force:YES];
        drawing = NO;
        echo = YES;
        id<MTLCommandBuffer> b = [queue() commandBuffer];
        [b addCompletedHandler:^(id<MTLCommandBuffer> _) {
            NSMutableData *data = [NSMutableData dataWithLength:w * h * 4];
            [texture getBytes:data.mutableBytes bytesPerRow:w * 4 fromRegion:MTLRegionMake2D(0, 0, w, h) mipmapLevel:0];
            const uint8_t *p = data.bytes;
            NSMutableArray *lumas = [NSMutableArray new]; BOOL empty = NO;
            for (NSValue *v in places) {
                CGRect f = CGRectIntersection(CGRectIntegral(v.CGRectValue), CGRectMake(0, 0, w, h));
                double sum = 0; NSUInteger n = 0, none = 0;
                for (size_t y = CGRectGetMinY(f); y < CGRectGetMaxY(f); y++) for (size_t x = CGRectGetMinX(f); x < CGRectGetMaxX(f); x++, n++) {
                    const uint8_t *c = p + (y * w + x) * 4; sum += 0.0722 * c[0] + 0.7152 * c[1] + 0.2126 * c[2]; none += !c[3];
                }
                [lumas addObject:@(n ? round(sum / n) / 255 : 1)];
                empty |= none * 2 > n;
            }
            dispatch_async(dispatch_get_main_queue(), ^{ then(empty ? nil : lumas); });
        }];
        [b commit];
    });
}

/**
 * The bar measures how light the app is under its parts, to be read on it. The display server tells it on a device: here it
 * is told each time the screen changed.
 */
static void measureLuma(void) {
    static NSArray *last; static int launch; static BOOL measuring;
    if (measuring) { unmeasured = YES; return; }
    if (!followsLuma || statusBar.hidden || !lumaViews.count) return;
    SEL tell = NSSelectorFromString(@"backdropLayer:didChangeLuma:");
    void (^say)(UIView *, double) = ^(UIView *v, double luma) { if ([v respondsToSelector:tell]) ((void (*)(id, SEL, id, double))objc_msgSend)(v, tell, v.layer, luma); };
    // An app starts on its launch screen, light or dark: between its two thresholds, the bar keeps the ink it had there. It
    // reads the lumas at the end of the turn: the next ones wait for another.
    BOOL dark = statusWindow.traitCollection.userInterfaceStyle == UIUserInterfaceStyleDark;
    if (!launch) {
        launch = 1; unmeasured = YES;
        for (UIView *v in lumaViews) say(v, dark ? 0 : 1);
        return;
    }
    NSMutableArray *places = [NSMutableArray new];
    for (UIView *v in lumaViews) [places addObject:[NSValue valueWithCGRect:[v convertRect:v.bounds toView:nil]]];
    NSArray<UIView *> *views = lumaViews;
    measuring = YES;
    lumasOf(places, ^(NSArray<NSNumber *> *lumas) {
        measuring = NO;
        if (views != lumaViews || !lumas) { unmeasured = YES; return; }
        if (launch == 1) {
            // When most of its parts are over the opposite of the launch screen, the whole bar turns first, then the others.
            launch = 2;
            NSUInteger turned = 0;
            for (NSNumber *l in lumas) turned += dark ? l.doubleValue > 0.7 : l.doubleValue < 0.4;
            if (turned * 2 > lumas.count) {
                unmeasured = YES;
                for (UIView *v in views) say(v, dark ? 1 : 0);
                return;
            }
        }
        if ([lumas isEqual:last]) return;
        last = lumas;
        [views enumerateObjectsUsingBlock:^(UIView *v, NSUInteger i, BOOL *_) { say(v, [lumas[i] doubleValue]); }];
    });
}

/** SpringBoard's status bar, with what the simulator of Xcode shows: the time, no operator, Wi-Fi and a full battery. */
static void updateStatusBar(void) {
    static NSString *shown, *date; static UIColor *ink; static BOOL set;
    if (!statusWindow) {
        static BOOL none; if (none) return;
        dlopen("/System/Library/PrivateFrameworks/SystemStatusUI.framework/SystemStatusUI", RTLD_NOW);
        none = !NSClassFromString(@"STUIStatusBar") || getenv("COMPOSE_SWIFTUI_SIMULATOR_NO_STATUS_BAR");
        if (none) return;
        statusWindow = [[SimulatorStatusBarWindow alloc] initWithWindowScene:theScene];
        statusWindow.windowLevel = UIWindowLevelStatusBar; statusWindow.backgroundColor = UIColor.clearColor; statusWindow.opaque = NO;
        if (sensors.size.width > 0 && sensors.origin.y == 0) {
            // Beside a notch: SpringBoard has a bar for each width of screen, the wide one if there is.
            int w = (int)(MIN(size.width, size.height) * scale);
            if (w == 1125 && corners == 44) w = 1080;
            NSString *name = [NSString stringWithFormat:@"STUIStatusBarVisualProvider_Split%d", w];
            Class one = NSClassFromString([name stringByAppendingString:@"_Wide"]) ?: NSClassFromString(name);
            if (one) replaceStatic(@"STUIStatusBarVisualProvider_Phone", @"visualProviderSubclassForScreen:visualProviderInfo:", ^Class(id me, id screen, id info) { return one; });
        }
        statusBar = [[NSClassFromString(@"STUIStatusBar") alloc] initWithStyle:0];
        [statusWindow addSubview:statusBar];
        // Laid out for the language of the device, as SpringBoard's, not for the app's.
        BOOL leftwards = [NSLocale characterDirectionForLanguage:NSLocale.preferredLanguages.firstObject ?: @"en"] == NSLocaleLanguageDirectionRightToLeft;
        statusWindow.traitOverrides.layoutDirection = leftwards ? UITraitEnvironmentLayoutDirectionRightToLeft : UITraitEnvironmentLayoutDirectionLeftToRight;
        statusWindow.semanticContentAttribute = statusBar.semanticContentAttribute = leftwards ? UISemanticContentAttributeForceRightToLeft : UISemanticContentAttributeForceLeftToRight;
        statusWindow.hidden = NO;
    }
    // What is set again is drawn again, even the same.
    static CGSize placed; BOOL moved = !CGSizeEqualToSize(placed, size); placed = size;
    if (moved) statusWindow.frame = (CGRect){CGPointZero, size};
    static CAShapeLayer *handle;
    if (idiom == UIUserInterfaceIdiomPad && moved) {
        // The handle that resizes the window: 30 points of a circle around the centre of the corner, or a quarter of it.
        if (!handle) { handle = [CAShapeLayer layer]; [statusWindow.layer addSublayer:handle]; }
        CGFloat corner = MAX(corners, 18), r = corner - 6, half = MIN(M_PI_4, 14.982 / r);
        handle.path = [UIBezierPath bezierPathWithArcCenter:CGPointMake(size.width - corner, size.height - corner) radius:r startAngle:M_PI_4 - half endAngle:M_PI_4 + half clockwise:YES].CGPath;
        handle.fillColor = nil; handle.strokeColor = [UIColor colorWithWhite:0.5 alpha:1].CGColor; handle.lineWidth = 3.5; handle.lineCap = kCALineCapRound; handle.contentsScale = scale;
    }
    CGRect bar = CGRectMake(0, 0, size.width, statusBar.intrinsicContentSize.height > 0 ? statusBar.intrinsicContentSize.height : insets.top);
    if (!CGRectEqualToRect(statusBar.frame, bar)) statusBar.frame = bar;
    UIViewController *hides = decides(@selector(childViewControllerForStatusBarHidden)), *styles = decides(@selector(childViewControllerForStatusBarStyle));
    BOOL hidden = fold || hides.prefersStatusBarHidden || (idiom == UIUserInterfaceIdiomPhone && size.width > size.height);
    if (statusBar.hidden != hidden) statusBar.hidden = hidden;
    if (handle.hidden != hidden) handle.hidden = hidden;
    if (hidden != barHidden) { barHidden = hidden; if (CGRectIsEmpty(sensors)) remeasure(); }
    UIStatusBarStyle s = styles.preferredStatusBarStyle;
    // By default the bar chooses, from what is under it: see [measureLuma].
    UIColor *color = s == UIStatusBarStyleLightContent ? UIColor.whiteColor : s == UIStatusBarStyleDarkContent ? UIColor.blackColor : nil;
    if (color != ink || !set) { set = YES; ink = color; [statusBar setForegroundColor:color]; if (color) appLabel.textColor = color; }
    followsLuma = !color;
    NSMutableArray *found = [NSMutableArray new]; findLumaViews(statusBar, found);
    if (![found isEqual:lumaViews]) { lumaViews = found; measureLuma(); }
    if (!color) followInk(date);

    static NSString *appName; if (!appName) { NSDictionary *i = NSBundle.mainBundle.localizedInfoDictionary, *j = NSBundle.mainBundle.infoDictionary; appName = i[@"CFBundleDisplayName"] ?: j[@"CFBundleDisplayName"] ?: i[@"CFBundleName"] ?: j[@"CFBundleName"] ?: @""; }
    static NSDateFormatter *clock; if (!clock) { clock = [NSDateFormatter new]; clock.dateStyle = NSDateFormatterNoStyle; clock.timeStyle = NSDateFormatterShortStyle; clock.AMSymbol = @""; clock.PMSymbol = @""; }
    NSString *time = [[clock stringFromDate:NSDate.date] stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceCharacterSet];
    if ([time isEqual:shown]) return;
    shown = time;
    id data = [NSClassFromString(@"STUIStatusBarData") new], text = entry(@"String", @{@"stringValue": time});
    [data setValue:text forKey:@"timeEntry"]; [data setValue:text forKey:@"shortTimeEntry"];
    [data setValue:entry(@"Wifi", @{@"status": @5, @"displayValue": @3}) forKey:@"wifiEntry"];
    if (idiom == UIUserInterfaceIdiomPhone) {
        [data setValue:entry(@"Battery", @{@"capacity": @100}) forKey:@"mainBatteryEntry"];
        // The operator has a name, in the language of the device, where there is room for it: without sensors.
        NSBundle *board = [NSBundle bundleWithPath:[@(getenv("DYLD_ROOT_PATH") ?: "") stringByAppendingString:@"/System/Library/CoreServices/SpringBoard.app"]];
        NSString *language = [NSBundle preferredLocalizationsFromArray:board.localizations forPreferences:NSLocale.preferredLanguages].firstObject;
        NSString *operator = [NSDictionary dictionaryWithContentsOfFile:[board pathForResource:@"SpringBoard" ofType:@"strings" inDirectory:nil forLocalization:language]][@"SIMULATOR_CARRIER_STRING"] ?: @"Carrier";
        [data setValue:sensors.size.width > 0 ? entry(@"Cellular", @{@"status": @1}) : entry(@"Cellular", @{@"status": @1, @"string": operator}) forKey:@"cellularEntry"];
    } else {
        // The system speaks the first language of the device, the app one of those it knows.
        NSDateFormatter *day = [NSDateFormatter new]; day.locale = [NSLocale localeWithLocaleIdentifier:NSLocale.preferredLanguages.firstObject]; [day setLocalizedDateFormatFromTemplate:@"EEEEdMMMM"]; day.formattingContext = NSFormattingContextBeginningOfSentence;
        date = [day stringFromDate:NSDate.date];
        [data setValue:entry(@"String", @{@"stringValue": date}) forKey:@"dateEntry"];
        [data setValue:entry(@"Battery", @{@"capacity": @100, @"detailString": @"100", @"prominentlyShowsDetailString": @YES}) forKey:@"mainBatteryEntry"];
    }
    [statusBar updateWithData:data];
    if (date) {
        // The windows of iPadOS: the bar names the app after the date.
        if (!appLabel) { appLabel = [UILabel new]; appLabel.text = appName; [statusBar addSubview:appLabel]; }
        [statusBar layoutIfNeeded];
        UILabel *after = labelOf(statusBar, date);
        appLabel.font = [UIFont systemFontOfSize:after.font.pointSize weight:UIFontWeightBold]; appLabel.textColor = ink ?: after.textColor; [appLabel sizeToFit];
        CGRect f = [after convertRect:after.bounds toView:statusBar];
        BOOL leftwards = statusBar.effectiveUserInterfaceLayoutDirection == UIUserInterfaceLayoutDirectionRightToLeft;
        appLabel.frame = CGRectMake(leftwards ? CGRectGetMinX(f) - 10 - appLabel.bounds.size.width : CGRectGetMaxX(f) + 10, CGRectGetMidY(f) - appLabel.bounds.size.height / 2, appLabel.bounds.size.width, appLabel.bounds.size.height);
    }
}

// MARK: - The app

static void replace(Class c, NSString *selector, id block) {
    SEL s = NSSelectorFromString(selector);
    Method m = class_getInstanceMethod(c, s);
    if (!m) return;
    IMP new = imp_implementationWithBlock(block);
    if (!class_addMethod(c, s, new, method_getTypeEncoding(m))) method_setImplementation(m, new);
}

/**
 * Core Animation takes the windows for upside down (see [keepUpright]) and turns over what their layers draw: each
 * `drawInContext:` is given back the coordinates it has on a device.
 */
static void keepDrawingUpright(void) {
    static __thread const void *drawing;
    SEL s = @selector(drawInContext:);
    // Not `objc_copyClassList`, which makes the tens of thousands of classes of the frameworks ready for use.
    NSMutableArray<Class> *all = [NSMutableArray arrayWithObject:CALayer.class];
    for (uint32_t i = 0, n = _dyld_image_count(); i < n; i++) objc_enumerateClasses(_dyld_get_image_header(i), NULL, NULL, CALayer.class, ^(Class k, BOOL *stop) { if (k != CALayer.class) [all addObject:k]; });
    for (Class k in all) {
        unsigned count = 0;
        Method *methods = class_copyMethodList(k, &count);
        for (unsigned j = 0; j < count; j++) {
            if (method_getName(methods[j]) != s) continue;
            void (*original)(id, SEL, CGContextRef) = (void *)method_getImplementation(methods[j]);
            method_setImplementation(methods[j], imp_implementationWithBlock(^(CALayer *me, CGContextRef c) {
                const void *outer = drawing;
                BOOL turn = outer != (__bridge const void *)me && upsideDown(me);
                if (turn) {
                    CGRect b = me.bounds;
                    CGContextSaveGState(c);
                    CGContextTranslateCTM(c, 0, 2 * b.origin.y + b.size.height); CGContextScaleCTM(c, 1, -1);
                    drawing = (__bridge const void *)me;
                }
                original(me, s, c);
                if (turn) { CGContextRestoreGState(c); drawing = outer; }
            }));
        }
        free(methods);
    }

    // It keeps the buffer of a layer that changes size, with room to spare that ends up on the wrong side: a new one each time.
    void (*display)(id, SEL) = (void *)class_getMethodImplementation(CALayer.class, @selector(display));
    replace(CALayer.class, @"display", ^(CALayer *me) {
        static char drawn;
        CGSize now = me.bounds.size;
        NSValue *last = objc_getAssociatedObject(me, &drawn);
        if (last && !CGSizeEqualToSize(last.CGSizeValue, now)) { [CATransaction begin]; [CATransaction setDisableActions:YES]; me.contents = nil; [CATransaction commit]; }
        objc_setAssociatedObject(me, &drawn, [NSValue valueWithCGSize:now], OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        display(me, @selector(display));
    });
}

static void replaceStatic(NSString *c, NSString *selector, id block) {
    Class k = NSClassFromString(c);
    if (k) replace(object_getClass(k), selector, block);
}

/** Turns the methods of [c] whose name contains one of [words] into ones that do nothing. */
static void silence(NSString *c, NSArray<NSString *> *words) {
    unsigned n = 0;
    Method *m = class_copyMethodList(NSClassFromString(c), &n);
    for (unsigned i = 0; i < n; i++) {
        NSString *s = NSStringFromSelector(method_getName(m[i]));
        if (!strchr("v@Bq", method_getTypeEncoding(m[i])[0]) || [s hasPrefix:@"."] || [s hasPrefix:@"init"] || [s isEqual:@"dealloc"]) continue;
        for (NSString *w in words) if ([s containsString:w]) { method_setImplementation(m[i], imp_implementationWithBlock(^id(id me) { return nil; })); break; }
    }
    free(m);
}

/** What SpringBoard makes of an app when UIKit asks it for a scene: launched, one scene, active. */
static void run(UIApplication *app) {
    @autoreleasepool {
        mark("UIKit");
        id<UIApplicationDelegate> delegate = app.delegate;
        NSNotificationCenter *center = NSNotificationCenter.defaultCenter;
        // Calls the delegate and connects UIKit to its events.
        SEND(void, id, id, id, id)(app, SEL_("_callInitializationDelegatesWithActions:forScene:payload:fromOriginatingProcess:"), nil, nil, nil, nil);
        theScene = SEND(id, id, BOOL)(UIWindowScene.class, SEL_("_unassociatedWindowSceneForScreen:create:"), UIScreen.mainScreen, YES);
        dress();
        // The windows of iPadOS.
        if (idiom == UIUserInterfaceIdiomPad && [theScene respondsToSelector:SEL_("_setEnhancedWindowingEnabled:")]) SEND(void, BOOL)(theScene, SEL_("_setEnhancedWindowingEnabled:"), YES);

        UISceneConnectionOptions *options = class_createInstance(UISceneConnectionOptions.class, 0);
        UISceneConfiguration *config = nil;
        if ([delegate respondsToSelector:@selector(application:configurationForConnectingSceneSession:options:)]) config = [delegate application:app configurationForConnectingSceneSession:theScene.session options:options];
        static id<UIWindowSceneDelegate> sceneDelegate;
        Class sceneClass = config.delegateClass;
        if (!sceneClass) {
            NSArray *listed = [NSBundle.mainBundle objectForInfoDictionaryKey:@"UIApplicationSceneManifest"][@"UISceneConfigurations"][UIWindowSceneSessionRoleApplication];
            NSString *name = [listed.firstObject objectForKey:@"UISceneDelegateClassName"];
            if (name) sceneClass = NSClassFromString(name);
        }
        if (getenv("COMPOSE_SWIFTUI_SIMULATOR_DEBUG")) NSLog(@"scene %@ configuration %@ delegate %@", theScene, config, sceneClass);
        if (sceneClass) {
            sceneDelegate = [sceneClass new];
            theScene.delegate = sceneDelegate;
            if ([sceneDelegate respondsToSelector:@selector(scene:willConnectToSession:options:)]) [sceneDelegate scene:theScene willConnectToSession:theScene.session options:options];
            [center postNotificationName:UISceneWillConnectNotification object:theScene];
            if ([sceneDelegate respondsToSelector:@selector(sceneWillEnterForeground:)]) [sceneDelegate sceneWillEnterForeground:theScene];
            [center postNotificationName:UISceneWillEnterForegroundNotification object:theScene];
            if ([sceneDelegate respondsToSelector:@selector(sceneDidBecomeActive:)]) [sceneDelegate sceneDidBecomeActive:theScene];
        }
        [center postNotificationName:UISceneDidActivateNotification object:theScene];
        if (!sceneClass && [delegate respondsToSelector:@selector(applicationDidBecomeActive:)]) [delegate applicationDidBecomeActive:app];
        [center postNotificationName:UIApplicationDidBecomeActiveNotification object:app];

        offscreen = getenv("COMPOSE_SWIFTUI_SIMULATOR_OFFSCREEN") != NULL;
        if (offscreen) waitLess(); else { makeScreen(); startDisplay(); }
        frameTimer = [NSTimer timerWithTimeInterval:1.0 / 60 repeats:YES block:^(NSTimer *_) { tick(); }];
        [NSRunLoop.mainRunLoop addTimer:frameTimer forMode:NSRunLoopCommonModes];
        mark("scene");
    }
}

/** What the Home button does to the app, which saves then what it has to; it [ends] there, as when the system needs its memory. */
static void leave(BOOL ends) {
    UIApplication *app = UIApplication.sharedApplication;
    id<UIApplicationDelegate> delegate = app.delegate; id<UIWindowSceneDelegate> scene = (id)theScene.delegate;
    NSNotificationCenter *center = NSNotificationCenter.defaultCenter;
    if (away == UIApplicationStateBackground) { [NSUserDefaults.standardUserDefaults synchronize]; if (ends) _exit(0); return; }
    away = UIApplicationStateInactive;
    if ([scene respondsToSelector:@selector(sceneWillResignActive:)]) [scene sceneWillResignActive:theScene];
    else if (!scene && [delegate respondsToSelector:@selector(applicationWillResignActive:)]) [delegate applicationWillResignActive:app];
    [center postNotificationName:UISceneWillDeactivateNotification object:theScene];
    [center postNotificationName:UIApplicationWillResignActiveNotification object:app];
    away = UIApplicationStateBackground;
    if ([scene respondsToSelector:@selector(sceneDidEnterBackground:)]) [scene sceneDidEnterBackground:theScene];
    else if (!scene && [delegate respondsToSelector:@selector(applicationDidEnterBackground:)]) [delegate applicationDidEnterBackground:app];
    [center postNotificationName:UISceneDidEnterBackgroundNotification object:theScene];
    [center postNotificationName:UIApplicationDidEnterBackgroundNotification object:app];
    [NSUserDefaults.standardUserDefaults synchronize];
    if (ends) dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 500 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{ _exit(0); });
}

/** The app is opened again. */
static void come(void) {
    UIApplication *app = UIApplication.sharedApplication;
    id<UIApplicationDelegate> delegate = app.delegate; id<UIWindowSceneDelegate> scene = (id)theScene.delegate;
    NSNotificationCenter *center = NSNotificationCenter.defaultCenter;
    away = UIApplicationStateInactive;
    if ([scene respondsToSelector:@selector(sceneWillEnterForeground:)]) [scene sceneWillEnterForeground:theScene];
    else if (!scene && [delegate respondsToSelector:@selector(applicationWillEnterForeground:)]) [delegate applicationWillEnterForeground:app];
    [center postNotificationName:UISceneWillEnterForegroundNotification object:theScene];
    [center postNotificationName:UIApplicationWillEnterForegroundNotification object:app];
    away = UIApplicationStateActive;
    if ([scene respondsToSelector:@selector(sceneDidBecomeActive:)]) [scene sceneDidBecomeActive:theScene];
    else if (!scene && [delegate respondsToSelector:@selector(applicationDidBecomeActive:)]) [delegate applicationDidBecomeActive:app];
    [center postNotificationName:UISceneDidActivateNotification object:theScene];
    [center postNotificationName:UIApplicationDidBecomeActiveNotification object:app];
}

static BOOL simDisplayServicesStart(void) { return YES; }
static int simSleep(useconds_t us) { return starting ? 0 : usleep(us); }

static void readDevice(void) {
    NSArray<NSString *> *d = [@(getenv("COMPOSE_SWIFTUI_SIMULATOR_DEVICE") ?: "") componentsSeparatedByString:@","];
    if (d.count < 8) return;
    size = CGSizeMake(d[0].doubleValue, d[1].doubleValue); scale = d[2].doubleValue;
    insets = UIEdgeInsetsMake(d[3].doubleValue, 0, d[4].doubleValue, 0);
    corners = d.count > 8 ? d[8].doubleValue : 0;
    sensors = d.count > 12 ? CGRectMake(d[9].doubleValue, d[10].doubleValue, d[11].doubleValue, d[12].doubleValue) : CGRectZero;
    idiom = [d[5] isEqual:@"pad"] ? UIUserInterfaceIdiomPad : UIUserInterfaceIdiomPhone;
    if ([d[7] isEqual:@"iPhone Duo"]) { fold = FOLDED; insets = areas(UIInterfaceOrientationPortrait); }
    panel = d.count > 14 ? CGSizeMake(d[13].doubleValue, d[14].doubleValue) : CGSizeMake(size.width * scale, size.height * scale);
    style = [d[6] isEqual:@"dark"] ? UIUserInterfaceStyleDark : UIUserInterfaceStyleLight;
    // An app that only knows the landscape starts there on an iPhone; an iPad shows it upright.
    NSDictionary *i = NSBundle.mainBundle.infoDictionary;
    NSArray<NSString *> *o = i[@"UISupportedInterfaceOrientations~iphone"] ?: i[@"UISupportedInterfaceOrientations"];
    if (idiom == UIUserInterfaceIdiomPhone && o.count && ![[o componentsJoinedByString:@" "] containsString:@"Portrait"]) {
        size = CGSizeMake(size.height, size.width);
        orientation = UIInterfaceOrientationLandscapeRight;
        insets = areas(orientation);
    }
}

/** The part of the screen under the camera and the sensors, as SpringBoard describes it to the apps. */
static id sensorArea(void) {
    static id one; static CGRect of;
    if (CGRectIsEmpty(sensors)) return nil;
    if (!CGRectEqualToRect(of, sensors)) of = sensors, one = SEND(id, CGRect)([NSClassFromString(@"UISDisplaySingleRectShape") alloc], SEL_("initWithRect:"), sensors);
    return one;
}

__attribute__((constructor)) static void start(void) {
    // Also loaded into the services of the runtime, which only need the replaced functions.
    if (strcmp(getenv("COMPOSE_SWIFTUI_SIMULATOR_APP") ?: "", NSProcessInfo.processInfo.arguments[0].UTF8String)) return;
    mark("loaded");
    // For agents: on a device never used, what is already on the screen when it is asked for stays without its elements.
    if (getenv("COMPOSE_SWIFTUI_SIMULATOR_ELEMENTS")) keepElements();
    readDevice();
    replaceStatic(@"CADisplay", @"displays", ^id(id me) { return @[display()]; });
    replaceStatic(@"CADisplay", @"mainDisplay", ^id(id me) { return display(); });
    for (NSString *s in @[@"CADisplay", @"caDisplay", @"immutableCADisplay"]) replace(NSClassFromString(@"FBSDisplayConfiguration"), s, ^id(id me) { return display(); });
    for (NSString *c in @[@"FBSDisplayConfiguration", @"FBSDisplayIdentity"]) {
        for (NSString *s in @[@"isMainDisplay", @"isMainRootDisplay", @"isUIKitMainLike"]) replace(NSClassFromString(c), s, ^BOOL(id me) { return YES; });
        replace(NSClassFromString(c), @"type", ^NSInteger(id me) { return 0; });
    }
    for (NSString *s in @[@"displayConfiguration", @"_displayConfiguration"]) replace(UIScreen.class, s, ^id(id me) { return displayConfiguration(); });
    replace(UIScreen.class, @"_display", ^id(id me) { return display(); });
    CGRect (^bounds)(id) = ^CGRect(id me) { return (CGRect){CGPointZero, size}; };
    // The bounds turn with the device, those of reference stay upright.
    CGRect (^oriented)(id, NSInteger) = ^CGRect(id me, NSInteger o) {
        CGFloat a = MIN(size.width, size.height), b = MAX(size.width, size.height);
        return UIInterfaceOrientationIsLandscape(o) ? CGRectMake(0, 0, b, a) : CGRectMake(0, 0, a, b);
    };
    CGRect (^reference)(id) = ^CGRect(id me) { return oriented(me, UIInterfaceOrientationPortrait); };
    for (NSString *s in @[@"bounds", @"_mainSceneFrame", @"_interfaceOrientedMainSceneBounds"]) replace(UIScreen.class, s, bounds);
    for (NSString *s in @[@"_referenceBounds", @"_mainSceneReferenceBounds", @"_unjailedReferenceBounds"]) replace(UIScreen.class, s, reference);
    for (NSString *s in @[@"_unjailedReferenceBoundsForInterfaceOrientation:", @"_boundsForInterfaceOrientation:", @"_mainSceneBoundsForInterfaceOrientation:"]) replace(UIScreen.class, s, oriented);
    replace(UIScreen.class, @"nativeBounds", ^CGRect(id me) { return (CGRect){CGPointZero, panel}; });
    // From these UIKit knows which device this is, and the measures of its bars.
    replace(UIScreen.class, @"_nativeDisplayBounds", ^CGRect(id me) { return (CGRect){CGPointZero, panel}; });
    replace(UIScreen.class, @"_interfaceOrientation", ^NSInteger(id me) { return orientation; });
    replace(UIScreen.class, @"_maximumFramesPerSecond", ^NSInteger(id me) { return 60; });
    replace(UIScreen.class, @"_refreshRate", ^double(id me) { return 1.0 / 60; });
    replace(UIScreen.class, @"brightness", ^CGFloat(id me) { return 0.5; });
    replace(UIScreen.class, @"gamut", ^NSInteger(id me) { return UIDisplayGamutP3; });
    replace(UIDevice.class, @"_isHardwareKeyboardAvailable", ^BOOL(id me) { return YES; }); // the Mac's
    replace(UIApplication.class, @"_immediatelyUpdateSerializableKeyCommands", ^(id me) {}); // for the shortcuts SpringBoard shows
    replace(UIApplication.class, @"isPasscodeRequiredToUnlock", ^BOOL(id me) { return NO; });
    replace(UIApplication.class, @"isSuspended", ^BOOL(id me) { return NO; });
    replace(UIApplication.class, @"backgroundTimeRemaining", ^NSTimeInterval(id me) { return away == UIApplicationStateBackground ? 30 : DBL_MAX; });
    UIContentSizeCategory (*usual)(id, SEL) = (void *)class_getMethodImplementation(UIApplication.class, @selector(preferredContentSizeCategory));
    replace(UIApplication.class, @"preferredContentSizeCategory", ^UIContentSizeCategory(id me) { return category ?: usual(me, @selector(preferredContentSizeCategory)); });
    NSInteger (^turned)(id) = ^NSInteger(id me) { return orientation; };
    for (NSString *o in @[@"_sceneOrientation"]) replace(UIWindow.class, o, turned);
    for (NSString *o in @[@"_carefulChoiceOrientation", @"_currentExpectedInterfaceOrientation", @"_expectedViewOrientation", @"_frontMostAppOrientation", @"_getSpringBoardOrientation", @"_safeInterfaceOrientationForNoWindow", @"activeInterfaceOrientation", @"alertInterfaceOrientation", @"interfaceOrientation"]) replace(UIApplication.class, o, turned);
    replace(UIApplication.class, @"_canReceiveDeviceOrientationEvents", ^BOOL(id me) { return NO; });
    replace(UIScene.class, @"_canDynamicallySpecifySupportedInterfaceOrientations", ^BOOL(id me) { return idiom == UIUserInterfaceIdiomPhone; });
    replace(UIWindow.class, @"_windowOwnsInterfaceOrientation", ^BOOL(id me) { return NO; }); // the scene does
    replace(UIWindowScene.class, @"_interfaceOrientation", ^NSInteger(id me) { return orientation; });
    replace(UIScreen.class, @"scale", ^CGFloat(id me) { return scale; });
    replace(UIScreen.class, @"maximumFramesPerSecond", ^NSInteger(id me) { return 60; });
    for (NSString *s in @[@"nativeScale", @"_nativeScale"]) replace(UIScreen.class, s, ^CGFloat(id me) { return panel.width / MIN(size.width, size.height); });
    replace(UIScreen.class, @"_scale", ^CGFloat(id me) { return scale; });
    // Dictation has no server here, and asks again as soon as it is told so.
    replace(NSClassFromString(@"UIDictationConnection"), @"dictationConnnectionDidChangeAvailability:", ^(id me, id connection) {});
    // UIKit keeps the shape of the screen from its first use: bars and sheets follow its corners.
    replace(UIScreen.class, @"_exclusionArea", ^id(id me) { return sensorArea(); });
    for (NSString *s in @[@"_displayCornerRadius", @"_displayCornerRadiusIgnoringZoom", @"_traitCollectionDisplayCornerRadius"]) replace(UIScreen.class, s, ^CGFloat(id me) { return corners; });
    replace(UIScreen.class, @"_isEmbeddedScreen", ^BOOL(id me) { return YES; });
    mark("first functions");
    starting = YES; [UIScreen mainScreen]; starting = NO;
    mark("main screen");

    // The windows are drawn by this process: their contexts are its own.
    contexts = [NSHashTable weakObjectsHashTable];
    CAContext *(^local)(NSDictionary *) = ^(NSDictionary *options) {
        CAContext *c = [NSClassFromString(@"CAContext") localContextWithOptions:options];
        [contexts addObject:c];
        return c;
    };
    replaceStatic(@"CAContext", @"remoteContextWithOptions:", ^id(id me, NSDictionary *options) { return local(options); });
    replaceStatic(@"CAContext", @"remoteContext", ^id(id me) { return local(@{}); });
    // The rate UIKit asks the display server for its own update cycle: always 60 a second here.
    Class source = NSClassFromString(@"CADynamicFrameRateSource");
    replace(source, @"initWithDisplay:", ^id(id me, id d) { return me; });
    replace(source, @"setPaused:", ^(id me, BOOL paused) { });
    replace(source, @"isPaused", ^BOOL(id me) { return NO; });
    replace(source, @"setHighFrameRateReasons:count:", ^(id me, const unsigned *reasons, NSUInteger count) { });
    replace(source, @"setPreferredFrameRateRange:", ^(id me, CAFrameRateRange range) { });
    replace(source, @"preferredFrameRateRange", ^CAFrameRateRange(id me) { return CAFrameRateRangeDefault; });
    replace(source, @"commitDeadline", ^double(id me) { return CACurrentMediaTime() + 1.0 / 60; });
    replace(source, @"commitDeadlineAfterTimestamp:", ^double(id me, double t) { return t + 1.0 / 60; });
    replace(source, @"shiftFramePhaseBy:", ^BOOL(id me, double t) { return NO; });
    replace(source, @"dealloc", ^(__unsafe_unretained id me) { });
    replaceStatic(@"CADisplayLink", @"displayLinkWithTarget:selector:", ^id(id me, id target, SEL action) { return [SimulatorDisplayLink linkTo:target action:action]; });
    replaceStatic(@"CADisplayLink", @"displayLinkWithDisplay:target:selector:", ^id(id me, id display, id target, SEL action) { return [SimulatorDisplayLink linkTo:target action:action]; });
    replaceStatic(@"CADisplayLink", @"_displayLinkWithDisplay:target:selector:skipsOverrides:", ^id(id me, id display, id target, SEL action, BOOL skips) { return [SimulatorDisplayLink linkTo:target action:action]; });
    if (getenv("COMPOSE_SWIFTUI_SIMULATOR_DEBUG")) {
        void (*sendEvent)(id, SEL, UIEvent *) = (void *)class_getMethodImplementation(UIApplication.class, @selector(sendEvent:));
        replace(UIApplication.class, @"sendEvent:", ^(id me, UIEvent *e) { NSLog(@"event %@", e); sendEvent(me, @selector(sendEvent:), e); });
    }
    replace(UIView.class, @"drawViewHierarchyInRect:afterScreenUpdates:", ^BOOL(UIView *me, CGRect rect, BOOL after) { return drawHierarchy(me, rect); });

    keepDrawingUpright();
    mark("layers");
    replace(UIApplication.class, @"_runWithMainScene:transitionContext:completion:", ^(UIApplication *me, id scene, id context, id completion) { run(me); });

    UITraitCollection *(*seen)(id, SEL) = (void *)class_getMethodImplementation(UIScreen.class, @selector(traitCollection));
    replace(UIScreen.class, @"traitCollection", ^UITraitCollection *(id me) { return [seen(me, @selector(traitCollection)) traitCollectionByModifyingTraits:^(id<UIMutableTraits> t) {
        traits(t);
        if (size.width > size.height) t.horizontalSizeClass = UIUserInterfaceSizeClassRegular; // the screen, not the app
    }]; });
    // A window works its width class out of its size.
    UITraitCollection *(^fit)(UITraitCollection *) = ^(UITraitCollection *c) {
        return idiom == UIUserInterfaceIdiomPad || c.horizontalSizeClass == width() ? c : [c traitCollectionByModifyingTraits:^(id<UIMutableTraits> t) { t.horizontalSizeClass = width(); }];
    };
    SEL sized = SEL_("_traitCollectionForSize:parentCollection:"), applied = SEL_("_traitCollectionForSize:parentCollection:traitOverrideApplicator:");
    UITraitCollection *(*sizedWas)(id, SEL, CGSize, id) = (void *)class_getMethodImplementation(UIWindow.class, sized);
    UITraitCollection *(*appliedWas)(id, SEL, CGSize, id, id) = (void *)class_getMethodImplementation(UIWindow.class, applied);
    replace(UIWindow.class, @"_traitCollectionForSize:parentCollection:", ^UITraitCollection *(id me, CGSize s, id parent) { return fit(sizedWas(me, sized, s, parent)); });
    replace(UIWindow.class, @"_traitCollectionForSize:parentCollection:traitOverrideApplicator:", ^UITraitCollection *(id me, CGSize s, id parent, id over) { return fit(appliedWas(me, applied, s, parent, over)); });

    // Nor event server: the touches come from the window on the Mac.
    replaceStatic(@"BKSHIDEventDeliveryManager", @"sharedInstance", ^id(id me) { return nil; });
    silence(@"UIWindowScene", @[@"EventDeferring"]);
    silence(@"_UIEventDeferringManager", @[@"egin", @"nd", @"rocess", @"ecreate"]);

    for (Class c in @[UIWindowScene.class, NSClassFromString(@"_UIScreenBasedWindowScene") ?: UIWindowScene.class]) replace(c, @"_referenceBounds", reference);
    replace(UIWindowScene.class, @"_referenceBoundsForOrientation:", oriented);
    NSArray *(*windows)(id, SEL) = (void *)class_getMethodImplementation(UIWindowScene.class, @selector(windows));
    replace(UIWindowScene.class, @"windows", ^NSArray *(id me) {
        return [windows(me, @selector(windows)) filteredArrayUsingPredicate:[NSPredicate predicateWithBlock:^BOOL(id w, id _) { return w != statusWindow; }]];
    });
    // An app that turns itself, a video for example.
    replace(UIWindowScene.class, @"requestGeometryUpdateWithPreferences:errorHandler:", ^(id me, UIWindowSceneGeometryPreferences *p, void (^failed)(NSError *)) {
        if (![p isKindOfClass:UIWindowSceneGeometryPreferencesIOS.class]) return;
        UIInterfaceOrientationMask m = ((UIWindowSceneGeometryPreferencesIOS *)p).interfaceOrientations;
        if (!m || (m & (1 << orientation))) return;
        BOOL landscape = !(m & UIInterfaceOrientationMaskPortrait);
        dispatch_async(dispatch_get_main_queue(), ^{
            if (idiom == UIUserInterfaceIdiomPhone && accepted() & m) rotate(landscape ? UIInterfaceOrientationLandscapeRight : UIInterfaceOrientationPortrait); // an iPad leaves its windows as they are
            else if (failed) failed([NSError errorWithDomain:UISceneErrorDomain code:UISceneErrorCodeGeometryRequestDenied userInfo:nil]);
        });
    });
    replace(UIWindowScene.class, @"interfaceOrientation", ^NSInteger(id me) { return orientation; });
    replace(UIDevice.class, @"userInterfaceIdiom", ^NSInteger(id me) { return idiom; });
    // What the sensors, the status bar and the home indicator take of the screen: UIKit works out from it the safe areas,
    // and how far the bars reach into them.
    CGFloat (^indicator)(id) = ^CGFloat(id me) { return idiom == UIUserInterfaceIdiomPhone && insets.bottom > 0 ? 21 : 0; };
    UIEdgeInsets (^upright)(id) = ^UIEdgeInsets(id me) { return areas(UIInterfaceOrientationPortrait); }, (^onLeft)(id) = ^UIEdgeInsets(id me) { return areas(UIInterfaceOrientationLandscapeLeft); }, (^onRight)(id) = ^UIEdgeInsets(id me) { return areas(UIInterfaceOrientationLandscapeRight); };
    UIEdgeInsets (^periphery)(id) = ^UIEdgeInsets(id me) { return fold ? UIEdgeInsetsZero : UIEdgeInsetsMake(CGRectGetMaxY(sensors), 0, 0, 0); };
    for (NSString *c in @[@"_UIDisplayInfoProvider", @"UISDisplayContext", @"UIApplicationSceneSettings", @"UIMutableApplicationSceneSettings"]) {
        replace(NSClassFromString(c), @"homeAffordanceOverlayAllowance", indicator);
        replace(NSClassFromString(c), @"peripheryInsets", periphery);
        for (NSString *s in @[@"safeAreaInsetsPortrait", @"safeAreaInsetsPortraitUpsideDown"]) replace(NSClassFromString(c), s, upright);
        replace(NSClassFromString(c), @"safeAreaInsetsLandscapeLeft", onLeft);
        replace(NSClassFromString(c), @"safeAreaInsetsLandscapeRight", onRight);
    }
    // A hidden status bar leaves its place to the app where no sensor takes it.
    UIEdgeInsets (^left)(NSInteger, BOOL) = ^UIEdgeInsets(NSInteger o, BOOL hidden) {
        UIEdgeInsets i = areas(o);
        if (hidden && !fold && CGRectIsEmpty(sensors)) i.top = 0;
        return i;
    };
    replace(UIWindow.class, @"_interfaceOrientationForSceneSafeAreaInsetsIncludingStatusBar:", ^NSInteger(id me, BOOL bar) { return orientation; });
    replace(UIWindowScene.class, @"_safeAreaInsetsForInterfaceOrientation:", ^UIEdgeInsets(id me, NSInteger o) { return left(o, barHidden); });
    replace(UIWindowScene.class, @"_safeAreaInsetsForInterfaceOrientation:statusBarHidden:", ^UIEdgeInsets(id me, NSInteger o, BOOL hidden) { return left(o, barHidden); }); // UIKit has no status bar here
    // A scene made for a screen has no delegate of its own.
    Class screenScene = NSClassFromString(@"_UIScreenBasedWindowScene");
    if (screenScene) class_replaceMethod(screenScene, @selector(setDelegate:), class_getMethodImplementation(UIScene.class, @selector(setDelegate:)), "v@:@");
    replace(UIScreenMode.class, @"size", ^CGSize(id me) { return panel; });
    replace(UISceneSession.class, @"role", ^NSString *(id me) { return UIWindowSceneSessionRoleApplication; });
    replace(UIApplication.class, @"connectedScenes", ^NSSet *(id me) { return theScene ? [NSSet setWithObject:theScene] : NSSet.set; });
    replace(UIApplication.class, @"applicationState", ^NSInteger(id me) { return away; });
    replace(UIScene.class, @"activationState", ^NSInteger(id me) { return away == UIApplicationStateBackground ? UISceneActivationStateBackground : away == UIApplicationStateInactive ? UISceneActivationStateForegroundInactive : UISceneActivationStateForegroundActive; });
}

#define REPLACES(new, old) { (const void *)new, (const void *)old }
__attribute__((used, section("__DATA,__interpose"))) static struct { const void *new, *old; } interposed[] = {
    REPLACES(simMachService, machService),
    REPLACES(simConnection, xpc_connection_create),
    REPLACES(simName, xpc_connection_get_name),
    REPLACES(simServiceMain, serviceMain),
    REPLACES(simDisplayServicesStart, BKSDisplayServicesStart),
    REPLACES(simSleep, usleep),
};
