// The Mac side of the simulator: a window that shows an app built for the iOS Simulator, with no simulator booted.
//
//   SimulatorHost <runtime root> <device library> <path of the .app> [--device <name>] [--style light|dark]
//                 [--language <code>] [--data <directory>] [--headless | --serve <port>] [--env NAME=VALUE]…
//   SimulatorHost <runtime root> --devices
//
// The runtime root can be `newest`: the newest iOS of Xcode. `--devices` lists the devices it has, the newest first.
//
// It starts the app as an ordinary process, on the frameworks of the iOS Simulator runtime of Xcode and with
// SimulatorDevice.m loaded, and gives it what a booted simulator gets from the Mac: Metal and IOSurface (from Apple's own
// server code, part of macOS), and the services of the runtime, each started when first asked for. The app draws into
// IOSurfaces, shown in the window; the mouse and the keyboard go back as touches and text.
//
// Commands on the standard input, one per line: `tap x y`, `drag x y x y [ms]`, `text …`, `backspace`,
// `style light|dark`, `rotate portrait|landscape|left|right`, `fold open|closed`, `textsize L|XXL|AccessibilityM…`, `slow on|off`,
// `shake`, `home`, `back`, `device <name>`, `open <url>`, `screenshot <path>`, `record <folder> <ms>`, `windows` (the views), `tree` (the elements),
// `wait <ms>`, `quit`.
//
// With `--serve`, the screen is in an IDE instead of a window, over a connection to 127.0.0.1:<port>, in the protocol of the
// plugin's `simstream`. To the viewer: [type: 1 byte][length: 4 bytes, big endian][payload], type 1 a JPEG of the screen when it
// changes, 2 a JSON message (`info`: the size, the corners and the settings of the device), 3 a PNG asked for by `screenshot`.
// From the viewer, a JSON object per line: down/move/up {x,y}, scroll {x,y,dx,dy}, text {s}, backspace, key {usage},
// button {name}, screenshot, command {s} (one of the commands above).

#import <AVFoundation/AVFoundation.h>
#import <Cocoa/Cocoa.h>
#import <CoreImage/CoreImage.h>
#import <IOSurface/IOSurface.h>
#import <Metal/Metal.h>
#import <QuartzCore/QuartzCore.h>
#import <dlfcn.h>
#import <mach-o/dyld.h>
#import <mach/mach.h>
#import <netinet/in.h>
#import <spawn.h>
#import <sys/mman.h>
#import <sys/stat.h>
#import <stdatomic.h>
#import <xpc/xpc.h>

extern mach_port_t xpc_endpoint_copy_listener_port_4sim(xpc_endpoint_t);
extern void xpc_connection_enable_sim2host_4sim(xpc_connection_t);
@interface NSObject (IOSurfaceRemoteServer)
- (id)initWithListener:(xpc_connection_t)listener options:(id)options;
@end

static NSString *root, *library, *data;
static NSMutableDictionary<NSString *, NSString *> *environment;
static NSMutableArray<NSNumber *> *children;

static pid_t running; // the app
static dispatch_semaphore_t gone;
static NSArray<NSString *> *again; // the arguments this process starts anew with once the app has left: another device
static atomic_bool quitting;
static xpc_object_t message(const char *kind, NSString *text);
static void tell(xpc_object_t message);

/** Leaves the app as the Home button does, for it to save what it has to, then stops the services, which write the preferences. */
static void quit(int status) {
    if (atomic_exchange(&quitting, true)) for (;;) pause();
    if (status == 0 && running && !kill(running, 0)) {
        tell(message("leave", nil));
        dispatch_semaphore_wait(gone, dispatch_time(DISPATCH_TIME_NOW, 3 * NSEC_PER_SEC));
    }
    NSArray<NSNumber *> *all; @synchronized (children) { all = children.copy; }
    for (NSNumber *pid in all) if (pid.intValue != running) kill(pid.intValue, SIGTERM);
    for (int i = 0; i < 50; i++) {
        BOOL left = NO;
        for (NSNumber *pid in all) if (pid.intValue != running && waitpid(pid.intValue, NULL, WNOHANG) == 0) left = YES;
        if (!left) break;
        usleep(20000);
    }
    for (NSNumber *pid in all) kill(pid.intValue, SIGKILL);
    if (again && status == 0) {
        char **args = calloc(again.count + 1, sizeof(char *)), path[4096]; uint32_t n = sizeof path;
        for (NSUInteger i = 0; i < again.count; i++) args[i] = strdup(again[i].UTF8String);
        for (int s = 1; s < NSIG; s++) signal(s, SIG_DFL);
        sigset_t none; sigemptyset(&none); sigprocmask(SIG_SETMASK, &none, NULL);
        // Neither the files nor the connections of this process go to the next one.
        for (int f = 3; f < 256; f++) fcntl(f, F_SETFD, FD_CLOEXEC);
        if (!_NSGetExecutablePath(path, &n)) execv(path, args);
        perror("execv");
    }
    exit(status);
}

static void fail(NSString *why) { fprintf(stderr, "%s\n", why.UTF8String); quit(1); }

/** Starts [command], the path of a program and its arguments, as a process of the simulator. */
static pid_t launch(NSArray<NSString *> *command) {
    char **env = calloc(environment.count + 1, sizeof(char *));
    __block int n = 0;
    [environment enumerateKeysAndObjectsUsingBlock:^(NSString *k, NSString *v, BOOL *stop) { env[n++] = strdup([NSString stringWithFormat:@"%@=%@", k, v].UTF8String); }];
    char **args = calloc(command.count + 1, sizeof(char *));
    for (NSUInteger i = 0; i < command.count; i++) args[i] = strdup(command[i].UTF8String);
    posix_spawn_file_actions_t files; posix_spawn_file_actions_init(&files);
    posix_spawn_file_actions_addopen(&files, 0, "/dev/null", O_RDONLY, 0);
    // The signals this process takes are the program's own again.
    posix_spawnattr_t how; posix_spawnattr_init(&how);
    sigset_t own; sigemptyset(&own); sigaddset(&own, SIGTERM); sigaddset(&own, SIGINT); sigaddset(&own, SIGHUP);
    posix_spawnattr_setsigdefault(&how, &own); posix_spawnattr_setflags(&how, POSIX_SPAWN_SETSIGDEF);
    pid_t pid = 0;
    int error = posix_spawn(&pid, args[0], &files, &how, args, env);
    if (error) { fprintf(stderr, "%s: %s\n", args[0], strerror(error)); return 0; }
    @synchronized (children) { [children addObject:@(pid)]; }
    return pid;
}

// MARK: - The services

/**
 * The command of each service of the runtime an app may ask for, started on the first request, as launchd starts them in
 * a booted simulator. Only the few an app can't do without: the others say no, as in a simulator that lacks them.
 */
static NSDictionary<NSString *, NSArray<NSString *> *> *programs(void) {
    static NSMutableDictionary *all;
    if (all) return all;
    all = [@{@"com.apple.MTLCompilerService": @[[root stringByAppendingString:@"/System/Library/Frameworks/Metal.framework/XPCServices/MTLCompilerService.xpc/MTLCompilerService"]]} mutableCopy];
    for (NSString *name in @[@"cfprefsd.xpc.daemon", @"trustd", @"securityd", @"pasteboard.pasted", @"geod"]) {
        NSString *file = [NSString stringWithFormat:@"%@/System/Library/LaunchDaemons/com.apple.%@.plist", root, name];
        NSDictionary *daemon = [NSDictionary dictionaryWithContentsOfFile:file];
        NSMutableArray *command = [daemon[@"ProgramArguments"] mutableCopy];
        if (!command.count) continue;
        command[0] = [root stringByAppendingString:command[0]];
        for (NSString *service in daemon[@"MachServices"]) all[service] = command;
    }
    return all;
}

static dispatch_queue_t broker;
static NSMutableDictionary<NSString *, xpc_object_t> *endpoints;
static NSMutableDictionary<NSString *, NSMutableArray *> *waiting; // the requests for a service that is starting
static NSMutableSet<NSArray<NSString *> *> *begun; // the programs of the services
static xpc_connection_t app;
static void received(xpc_object_t message);

static xpc_connection_t listener(dispatch_queue_t q) {
    xpc_connection_t c = xpc_connection_create(NULL, q);
    xpc_connection_enable_sim2host_4sim(c);
    CFBridgingRetain(c);
    return c;
}

static void answer(xpc_object_t request, xpc_endpoint_t endpoint) {
    xpc_object_t r = xpc_dictionary_create_reply(request);
    if (endpoint) xpc_dictionary_set_value(r, "endpoint", endpoint);
    xpc_connection_send_message(xpc_dictionary_get_remote_connection(request), r);
}

/** Starts the program of a service, which can have several. */
static BOOL begin(NSArray<NSString *> *program) {
    if (!program) return NO;
    if ([begun containsObject:program]) return YES;
    if (!launch(program)) return NO;
    [begun addObject:program];
    return YES;
}

static void request(xpc_connection_t peer, xpc_object_t m) {
    const char *kind = xpc_dictionary_get_string(m, "kind"), *name = xpc_dictionary_get_string(m, "name");
    if (!kind) return;
    NSString *n = name ? @(name) : nil;
    if (!strcmp(kind, "publish")) {
        endpoints[n] = xpc_dictionary_get_value(m, "endpoint");
        for (xpc_object_t w in waiting[n]) answer(w, endpoints[n]);
        waiting[n] = nil;
    } else if (!strcmp(kind, "service")) {
        if (endpoints[n]) return answer(m, endpoints[n]);
        if (waiting[n]) return [waiting[n] addObject:m];
        if (!begin(programs()[n])) return answer(m, nil);
        waiting[n] = [NSMutableArray arrayWithObject:m];
    } else {
        app = peer;
        dispatch_async(dispatch_get_main_queue(), ^{ received(m); });
    }
}

/** Serves Metal, IOSurface and the requests of the processes of the simulator, which find [broker] in their ports. */
static void serve(void) {
    void *metal = dlopen("/System/Library/PrivateFrameworks/MTLSimImplementation.framework/MTLSimImplementation", RTLD_NOW);
    void (*start)(xpc_connection_t, uint64_t) = metal ? dlsym(metal, "init_with_xpc_connection") : NULL;
    Class surfaces = NSClassFromString(@"IOSurfaceRemoteServer");
    if (!start || !surfaces) fail(@"This macOS has no Metal for the simulator.");
    endpoints = [NSMutableDictionary new]; waiting = [NSMutableDictionary new]; begun = [NSMutableSet new];
    dispatch_queue_t q = dispatch_get_global_queue(QOS_CLASS_USER_INTERACTIVE, 0);
    xpc_connection_t m = listener(q), s = listener(q);
    start(m, MTLCreateSystemDefaultDevice().registryID);
    static id server; server = [[surfaces alloc] initWithListener:s options:nil];
    endpoints[@"com.apple.metal.simulator"] = xpc_endpoint_create(m);
    endpoints[@"com.apple.IOSurface.Remote"] = xpc_endpoint_create(s);

    broker = dispatch_queue_create("dev.nucleusframework.simulator", DISPATCH_QUEUE_SERIAL);
    xpc_connection_t l = listener(broker);
    xpc_connection_set_event_handler(l, ^(xpc_object_t peer) {
        if (xpc_get_type(peer) != XPC_TYPE_CONNECTION) return;
        xpc_connection_set_target_queue(peer, broker);
        xpc_connection_set_event_handler(peer, ^(xpc_object_t e) { if (xpc_get_type(e) == XPC_TYPE_DICTIONARY) request(peer, e); });
        xpc_connection_resume(peer);
    });
    xpc_connection_resume(l);
    mach_port_t port = xpc_endpoint_copy_listener_port_4sim(xpc_endpoint_create(l));
    if (mach_ports_register(mach_task_self(), &port, 1) != KERN_SUCCESS) fail(@"Can't pass the services to the app.");
}

// MARK: - The files of the runtime

typedef struct { uint32_t file, page, count; } Run;
static const int PAGE = 14; // of 16 KB

/** The libraries of the runtime, in a few files of gigabytes. */
static NSArray<NSString *> *libraryFiles(void) {
    NSString *folder = [root stringByAppendingString:@"/System/Library/Caches/com.apple.dyld"];
    NSMutableArray *found = [NSMutableArray new];
    for (NSString *name in [[NSFileManager.defaultManager contentsOfDirectoryAtPath:folder error:nil] sortedArrayUsingSelector:@selector(compare:)])
        if ([name hasPrefix:@"dyld_sim_shared_cache_arm64"] && ![@[@"map", @"atlas"] containsObject:name.pathExtension]) [found addObject:[folder stringByAppendingPathComponent:name]];
    return found;
}

/** Calls [each] with the pages of [file], and which of them are in memory. */
static void residents(int file, void (^each)(const char *there, size_t count)) {
    struct stat s;
    if (fstat(file, &s) || !s.st_size) return;
    size_t count = (s.st_size + (1 << PAGE) - 1) >> PAGE;
    void *at = mmap(NULL, s.st_size, PROT_READ, MAP_SHARED, file, 0);
    char *there = calloc(count, 1);
    if (at != MAP_FAILED) { if (!mincore(at, s.st_size, there)) each(there, count); munmap(at, s.st_size); }
    free(there);
}

/**
 * An app that starts needs half a gigabyte of the libraries of iOS, in thousands of pieces that it reads one after the other:
 * more than ten seconds when they are not in memory. The pieces an earlier start needed are read ahead here, many at a time.
 */
static void readAhead(void) {
    struct stat known;
    NSString *build = environment[@"SIMULATOR_RUNTIME_BUILD_VERSION"];
    NSString *folder = [NSHomeDirectory() stringByAppendingPathComponent:@".compose-swiftui/simulator"];
    NSString *list = [folder stringByAppendingPathComponent:[@"pages-" stringByAppendingString:build.length ? build : @"unknown"]];
    if (stat(list.fileSystemRepresentation, &known)) {
        // None yet: what is in memory once the app is up and has been used a little.
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 20 * NSEC_PER_SEC), dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
            NSMutableData *runs = [NSMutableData new]; __block uint32_t number = 0; __block size_t total = 0;
            for (NSString *path in libraryFiles()) {
                int file = open(path.fileSystemRepresentation, O_RDONLY);
                residents(file, ^(const char *there, size_t count) {
                    for (size_t i = 0; i < count;) {
                        if (!(there[i] & MINCORE_INCORE)) { i++; continue; }
                        // Two pieces that nearly touch are one.
                        size_t end = i + 1;
                        for (size_t j = end; j < count && j < end + 3; j++) if (there[j] & MINCORE_INCORE) end = j + 1;
                        Run r = {number, (uint32_t)i, (uint32_t)(end - i)};
                        [runs appendBytes:&r length:sizeof r]; total += end - i;
                        i = end;
                    }
                });
                close(file); number++;
            }
            // Not what other apps have read of them over the day.
            if (total << PAGE >= 1ull << 30) return;
            [NSFileManager.defaultManager createDirectoryAtPath:folder withIntermediateDirectories:YES attributes:nil error:nil];
            [runs writeToFile:list atomically:YES];
        });
        return;
    }
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        NSData *runs = [NSData dataWithContentsOfFile:list];
        const Run *all = runs.bytes; size_t count = runs.length / sizeof(Run);
        NSMutableData *missing = [NSMutableData new]; NSMutableArray<NSNumber *> *files = [NSMutableArray new];
        for (NSString *path in libraryFiles()) {
            int file = open(path.fileSystemRepresentation, O_RDONLY); uint32_t number = (uint32_t)files.count;
            [files addObject:@(file)];
            residents(file, ^(const char *there, size_t pages) {
                for (size_t i = 0; i < count; i++) {
                    if (all[i].file != number || (size_t)all[i].page + all[i].count > pages) continue;
                    for (uint32_t p = 0; p < all[i].count; p++) if (!(there[all[i].page + p] & MINCORE_INCORE)) { [missing appendBytes:&all[i] length:sizeof(Run)]; break; }
                }
            });
        }
        const Run *left = missing.bytes; size_t n = missing.length / sizeof(Run);
        static _Atomic size_t next;
        dispatch_group_t done = dispatch_group_create();
        dispatch_queue_t readers = dispatch_queue_create("simulator.read", DISPATCH_QUEUE_CONCURRENT);
        for (int t = 0; t < 12 && n; t++) dispatch_group_async(done, readers, ^{
            const size_t room = 1 << 20;
            char *into = malloc(room);
            for (size_t i; (i = next++) < n;) {
                off_t at = (off_t)left[i].page << PAGE, end = at + ((off_t)left[i].count << PAGE);
                while (at < end) { ssize_t got = pread(files[left[i].file].intValue, into, MIN((off_t)room, end - at), at); if (got <= 0) break; at += got; }
            }
            free(into);
        });
        dispatch_group_notify(done, readers, ^{ for (NSNumber *f in files) close(f.intValue); (void)missing; });
    });
}

static xpc_object_t message(const char *kind, NSString *name) {
    xpc_object_t m = xpc_dictionary_create(NULL, NULL, 0);
    xpc_dictionary_set_string(m, "kind", kind);
    if (name) xpc_dictionary_set_string(m, "name", name.UTF8String);
    return m;
}

static void tell(xpc_object_t m) { if (app) xpc_connection_send_message(app, m); }

static void touch(NSString *phase, CGPoint p) {
    xpc_object_t m = message("touch", phase);
    xpc_dictionary_set_double(m, "x", p.x); xpc_dictionary_set_double(m, "y", p.y);
    tell(m);
}

// MARK: - The window

static BOOL headless;
static NSSize points = {402, 874};
static NSArray *frames; // the IOSurfaces the app draws into
static BOOL dark;
static dispatch_semaphore_t ready; // the app has a screen
static dispatch_semaphore_t saved; // the screenshot asked for by a command is written

static NSString *copying; // the picture asked for the clipboard
static NSString *sending; // the picture asked for by the viewer
static NSString *onDesktop(NSString *kind);
static BOOL recording(void);
@interface ScreenView : NSView @end
static ScreenView *view;
static NSWindow *window;
static CALayer *glass, *hidden; // the screen, and what the camera and the sensors hide of it
static NSRect sensors; // in portrait
static CGFloat corners;
static NSInteger held = 1; // the UIInterfaceOrientation
static NSInteger folded; // of a device that folds: 1 closed, 2 open
static NSString *deviceName, *absent; // why the app is not on the screen: "home" or "lock"
static CALayer *cover, *column; static CATextLayer *hour, *coverTitle, *coverHint; static CALayer *signs;
static const CGFloat SIDE = 44; // the bar of buttons
static CGFloat zoom; // points of the window per point of the device; 0: as large as the display allows, up to 1
static BOOL slow; static NSUInteger textSize = 3;
static NSArray<NSString *> *textSizes(void) { return @[@"XS", @"S", @"M", @"L", @"XL", @"XXL", @"XXXL", @"AccessibilityM", @"AccessibilityL", @"AccessibilityXL", @"AccessibilityXXL", @"AccessibilityXXXL"]; }
static void placeGlass(void);
static void refresh(void);
static void fitWindow(void);
static void showDevice(NSString *name);
static void toggleRecording(void);
static void sendInfo(void);
static void drawOver(void);

@implementation ScreenView { CGPoint _finger; BOOL _scrolling, _down; }
- (void)layout { [super layout]; placeGlass(); }
- (BOOL)acceptsFirstResponder { return YES; }
- (BOOL)acceptsFirstMouse:(NSEvent *)e { return YES; }
- (CGPoint)point:(NSEvent *)e {
    NSPoint p = [self convertPoint:e.locationInWindow fromView:nil];
    return CGPointMake(p.x * points.width / self.bounds.size.width, (self.bounds.size.height - p.y) * points.height / self.bounds.size.height);
}
- (void)mouseDown:(NSEvent *)e { if (absent) [self goBack:nil]; else _down = YES, touch(@"down", [self point:e]); }
- (void)mouseDragged:(NSEvent *)e { if (_down) touch(@"move", [self point:e]); }
- (void)mouseUp:(NSEvent *)e { if (_down) touch(@"up", [self point:e]); _down = NO; }
/** Scrolling with the wheel or two fingers drags a finger from the pointer. */
- (void)scrollWheel:(NSEvent *)e {
    if (absent || e.momentumPhase != NSEventPhaseNone) return; // iOS has its own momentum.
    BOOL wheel = e.phase == NSEventPhaseNone;
    if (!_scrolling && (wheel || e.phase == NSEventPhaseBegan)) { _scrolling = YES; _finger = [self point:e]; touch(@"down", _finger); }
    CGFloat k = e.hasPreciseScrollingDeltas ? 1 : 12;
    _finger.x += e.scrollingDeltaX * k; _finger.y += e.scrollingDeltaY * k;
    if (_scrolling) touch(@"move", _finger);
    [NSObject cancelPreviousPerformRequestsWithTarget:self selector:@selector(lift) object:nil];
    if (wheel) [self performSelector:@selector(lift) withObject:nil afterDelay:0.12];
    else if (e.phase & (NSEventPhaseEnded | NSEventPhaseCancelled)) [self lift];
}
- (void)lift { if (_scrolling) touch(@"up", _finger); _scrolling = NO; }
- (void)keyDown:(NSEvent *)e { [self interpretKeyEvents:@[e]]; }
- (void)insertText:(id)text { tell(message("text", [text isKindOfClass:NSAttributedString.class] ? [text string] : text)); }
- (void)insertNewline:(id)sender { tell(message("text", @"\n")); }
- (void)insertTab:(id)sender { tell(message("text", @"\t")); }
- (void)deleteBackward:(id)sender { tell(message("backspace", nil)); }
- (void)doCommandBySelector:(SEL)s { if ([self respondsToSelector:s]) [super doCommandBySelector:s]; }
- (void)paste:(id)sender { NSString *s = [NSPasteboard.generalPasteboard stringForType:NSPasteboardTypeString]; if (s) tell(message("text", s)); }
- (void)toggleStyle:(id)sender { dark = !dark; tell(message("style", dark ? @"dark" : @"light")); placeGlass(); refresh(); }
- (void)rotateLeft:(id)sender { tell(message("rotate", @"left")); }
- (void)rotateRight:(id)sender { tell(message("rotate", @"right")); }
- (void)fold:(id)sender { if (folded) tell(message("fold", nil)); else showDevice(@"iPhone Duo"); }
- (void)shake:(id)sender { tell(message("shake", nil)); }
- (void)toggleSlow:(id)sender { slow = !slow; tell(message("slow", slow ? @"on" : @"off")); refresh(); }
- (void)leaveFor:(NSString *)why { tell(message("home", nil)); absent = why; placeGlass(); refresh(); }
- (void)goBack:(id)sender { absent = nil; tell(message("back", nil)); placeGlass(); refresh(); }
- (void)home:(id)sender { if (absent) [self goBack:nil]; else [self leaveFor:@"home"]; }
- (void)lock:(id)sender { if (absent) [self goBack:nil]; else [self leaveFor:@"lock"]; }
- (void)resizeText:(NSMenuItem *)sender { textSize = MIN(textSizes().count - 1, (NSUInteger)MAX(0, sender.tag < 100 ? sender.tag : (NSInteger)textSize + sender.tag - 200)); tell(message("textsize", textSizes()[textSize])); refresh(); }
- (void)chooseDevice:(NSMenuItem *)sender { if (![sender.title isEqual:deviceName]) showDevice(sender.title); }
- (void)resizeWindow:(NSMenuItem *)sender { CGFloat now = view.bounds.size.height / points.height; zoom = sender.tag == 0 ? 0 : sender.tag == 1 ? 1 : now * (sender.tag == 2 ? 1.15 : 1 / 1.15); fitWindow(); }
- (void)stayOnTop:(id)sender { window.level = window.level == NSFloatingWindowLevel ? NSNormalWindowLevel : NSFloatingWindowLevel; }
- (void)record:(id)sender { toggleRecording(); }
/** The device writes the picture, read back for the clipboard. */
- (void)copyScreen:(id)sender {
    NSString *file = [NSTemporaryDirectory() stringByAppendingPathComponent:[NSString stringWithFormat:@"simulator-%@.png", NSUUID.UUID.UUIDString]];
    copying = file; tell(message("screenshot", file));
}
- (BOOL)validateMenuItem:(NSMenuItem *)i {
    SEL a = i.action;
    BOOL on = a == @selector(toggleStyle:) ? dark : a == @selector(toggleSlow:) ? slow : a == @selector(record:) ? recording() : a == @selector(stayOnTop:) ? window.level == NSFloatingWindowLevel
        : a == @selector(chooseDevice:) ? [i.title isEqual:deviceName] : a == @selector(resizeText:) ? i.tag == (NSInteger)textSize : NO;
    i.state = on ? NSControlStateValueOn : NSControlStateValueOff;
    return a != @selector(fold:) || folded || i.menu.supermenu == nil;
}
- (void)saveScreen:(id)sender { tell(message("screenshot", onDesktop(@"png"))); }
@end

/** A symbol of the Mac's, in white. */
static NSImage *symbol(NSString *name, CGFloat points) {
    return [[NSImage imageWithSystemSymbolName:name accessibilityDescription:nil] imageWithSymbolConfiguration:[[NSImageSymbolConfiguration configurationWithPointSize:points weight:NSFontWeightMedium] configurationByApplyingConfiguration:[NSImageSymbolConfiguration configurationWithPaletteColors:@[dark || absent ? NSColor.whiteColor : NSColor.blackColor]]]];
}

/** The hour and the signs of a device that folds, which are in a corner of their own beside the app: UIKit has no such bar here. */
static void placeColumn(CGFloat k) {
    column.hidden = !folded;
    if (!folded) return;
    static NSDateFormatter *f; if (!f) { f = [NSDateFormatter new]; f.dateFormat = @"H:mm"; }
    BOOL wide = points.width > points.height;
    CGFloat x = folded == 2 && !wide ? points.width - 72 : folded == 1 && held == 3 ? 42 : points.width - 42;
    CGFloat y = folded == 2 ? (wide ? 36 : 28) : held == 4 ? points.height - 138 : 92;
    hour.string = [f stringFromDate:NSDate.date];
    hour.fontSize = 17 * k; hour.foregroundColor = (dark || absent ? NSColor.whiteColor : NSColor.blackColor).CGColor;
    hour.frame = CGRectMake((x - 40) * k, (points.height - y - 11) * k, 80 * k, 21 * k);
    NSArray *names = @[@"cellularbars", @"wifi", @"battery.100percent"]; CGFloat at = x - 31;
    for (NSUInteger i = 0; i < 3; i++) {
        CALayer *l = signs.sublayers[i]; NSImage *s = symbol(names[i], 12);
        l.contents = [s layerContentsForContentsScale:3]; l.frame = CGRectMake(at * k, (points.height - y - 24 - s.size.height / 2) * k, s.size.width * k, s.size.height * k);
        at += s.size.width + 4;
    }
}

/** What takes the place of the app in the background: there is no home screen here. */
static void placeCover(CGFloat k) {
    cover.hidden = !absent;
    cover.frame = glass.bounds;
    cover.backgroundColor = ([absent isEqual:@"lock"] ? NSColor.blackColor : [NSColor colorWithSRGBRed:0.22 green:0.25 blue:0.42 alpha:1]).CGColor;
    coverTitle.fontSize = 22 * k; coverTitle.frame = CGRectMake(0, cover.bounds.size.height / 2, cover.bounds.size.width, 28 * k);
    coverHint.string = [absent isEqual:@"lock"] ? @"Locked. Click to unlock" : @"In the background. Click to go back";
    coverHint.fontSize = 15 * k; coverHint.frame = CGRectMake(0, cover.bounds.size.height / 2 - 26 * k, cover.bounds.size.width, 20 * k);
}

/** Fits the screen in the window, with the corners and the sensors of the device. */
static void placeGlass(void) {
    if (headless || !view) return;
    CGFloat k = view.bounds.size.height / points.height;
    BOOL landscape = points.width > points.height;
    // Turned to the left, the top of the device is on the left; to the right, on the right.
    NSRect r = !landscape ? sensors : held == 4 ? NSMakeRect(points.width - NSMaxY(sensors), sensors.origin.x, sensors.size.height, sensors.size.width)
        : NSMakeRect(sensors.origin.y, points.height - NSMaxX(sensors), sensors.size.height, sensors.size.width);
    [CATransaction begin]; [CATransaction setDisableActions:YES];
    glass.frame = view.bounds;
    glass.cornerRadius = (folded == 2 ? 55 : corners) * k;
    // The outer screen of a device that folds is nearly square on the side of its hinge.
    CACornerMask topLeft = kCALayerMinXMaxYCorner, topRight = kCALayerMaxXMaxYCorner, lowLeft = kCALayerMinXMinYCorner, lowRight = kCALayerMaxXMinYCorner;
    glass.maskedCorners = folded != 1 ? topLeft | topRight | lowLeft | lowRight : held == 3 ? topLeft | topRight : held == 4 ? lowLeft | lowRight : topRight | lowRight;
    hidden.hidden = folded == 2;
    hidden.frame = CGRectMake(r.origin.x * k, (points.height - NSMaxY(r)) * k, r.size.width * k, r.size.height * k);
    hidden.cornerRadius = MIN(r.size.width, r.size.height) * k / (sensors.origin.y > 0 ? 2 : 1.6);
    // A notch only has the corners of its far side.
    hidden.maskedCorners = sensors.origin.y > 0 ? kCALayerMinXMinYCorner | kCALayerMaxXMinYCorner | kCALayerMinXMaxYCorner | kCALayerMaxXMaxYCorner
        : landscape && held == 4 ? kCALayerMinXMinYCorner | kCALayerMinXMaxYCorner : landscape ? kCALayerMaxXMinYCorner | kCALayerMaxXMaxYCorner : kCALayerMinXMinYCorner | kCALayerMaxXMinYCorner;
    placeCover(k); placeColumn(k);
    [CATransaction commit];
    drawOver();
}

/** The screen of the device, and the bar of buttons on its right. */
@interface FrameView : NSView <NSWindowDelegate> @end
static NSView *buttons;
static void tighten(BOOL low);
@implementation FrameView
- (void)resizeSubviewsWithOldSize:(NSSize)_ {
    NSSize s = self.bounds.size;
    view.frame = NSMakeRect(0, 0, s.width - SIDE, s.height);
    tighten(s.height < 540);
    buttons.frame = NSMakeRect(s.width - SIDE, s.height - buttons.fittingSize.height - 6, SIDE, buttons.fittingSize.height);
}
- (NSSize)windowWillResize:(NSWindow *)w toSize:(NSSize)new {
    NSSize c = [w contentRectForFrameRect:(NSRect){NSZeroPoint, new}].size;
    CGFloat k = MAX(0.25, MAX(c.height / points.height, (c.width - SIDE) / points.width));
    zoom = k;
    return [w frameRectForContentRect:NSMakeRect(0, 0, round(points.width * k) + SIDE, round(points.height * k))].size;
}
- (void)windowWillClose:(NSNotification *)_ { quit(0); }
@end

static void fitWindow(void) {
    if (headless) return;
    if (!window) { view.frame = (NSRect){NSZeroPoint, points}; placeGlass(); sendInfo(); return; }
    NSRect room = (window.screen ?: NSScreen.mainScreen).visibleFrame;
    CGFloat most = MIN((room.size.height - 40) / points.height, (room.size.width - SIDE) / points.width), k = MAX(0.25, MIN(zoom ?: 1, most));
    // The top left corner of the window stays where it is, as long as all of it is on the display.
    NSRect was = window.frame, new = [window frameRectForContentRect:NSMakeRect(0, 0, round(points.width * k) + SIDE, round(points.height * k))];
    new.origin = NSMakePoint(MAX(NSMinX(room), MIN(NSMinX(was), NSMaxX(room) - new.size.width)), MAX(NSMinY(room), NSMaxY(was) - new.size.height));
    [window setFrame:new display:YES];
    [window.contentView resizeSubviewsWithOldSize:NSZeroSize];
    window.title = [NSString stringWithFormat:@"%@ — %@", coverTitle.string, folded == 2 ? [deviceName stringByAppendingString:@" (open)"] : deviceName];
    placeGlass(); refresh();
}

// MARK: - A film of the screen

static AVAssetWriter *writer; static AVAssetWriterInput *pictures; static AVAssetWriterInputPixelBufferAdaptor *adaptor;
static CFTimeInterval started;
static BOOL recording(void) { return writer != nil; }

/** Adds what is shown now to the film. */
static void filmFrame(IOSurfaceRef s) {
    if (!writer || !pictures.readyForMoreMediaData) return;
    CVPixelBufferRef from = NULL, to = NULL;
    CVPixelBufferCreateWithIOSurface(NULL, s, NULL, &from);
    CVPixelBufferPoolCreatePixelBuffer(NULL, adaptor.pixelBufferPool, &to);
    if (from && to) {
        // A copy: the app draws again into its own. A screen turned meanwhile is fitted into the film.
        static CIContext *context; if (!context) context = [CIContext context];
        CIImage *i = [CIImage imageWithCVPixelBuffer:from];
        CGFloat w = CVPixelBufferGetWidth(to), h = CVPixelBufferGetHeight(to), k = MIN(w / i.extent.size.width, h / i.extent.size.height);
        i = [i imageByApplyingTransform:CGAffineTransformMake(k, 0, 0, k, (w - k * i.extent.size.width) / 2, (h - k * i.extent.size.height) / 2)];
        CIImage *back = [[CIImage imageWithColor:CIColor.blackColor] imageByCroppingToRect:CGRectMake(0, 0, w, h)];
        [context render:[i imageByCompositingOverImage:back] toCVPixelBuffer:to];
        [adaptor appendPixelBuffer:to withPresentationTime:CMTimeMakeWithSeconds(CACurrentMediaTime() - started, 600)];
    }
    if (from) CVPixelBufferRelease(from);
    if (to) CVPixelBufferRelease(to);
}

static NSString *onDesktop(NSString *kind) {
    NSDateFormatter *f = [NSDateFormatter new]; f.dateFormat = @"yyyy-MM-dd HH.mm.ss";
    NSString *name = [NSString stringWithFormat:@"%@ %@.%@", coverTitle.string, [f stringFromDate:NSDate.date], kind];
    return [NSSearchPathForDirectoriesInDomains(NSDesktopDirectory, NSUserDomainMask, YES).firstObject stringByAppendingPathComponent:name];
}

static IOSurfaceRef current; // what the window shows
static void toggleRecording(void) {
    if (!writer) {
        if (!current) return;
        // Twice the points of the device, in even numbers.
        int w = points.width / 2, h = points.height / 2;
        writer = [AVAssetWriter assetWriterWithURL:[NSURL fileURLWithPath:onDesktop(@"mp4")] fileType:AVFileTypeMPEG4 error:nil];
        pictures = [AVAssetWriterInput assetWriterInputWithMediaType:AVMediaTypeVideo outputSettings:@{AVVideoCodecKey: AVVideoCodecTypeH264, AVVideoWidthKey: @(w * 4), AVVideoHeightKey: @(h * 4)}];
        pictures.expectsMediaDataInRealTime = YES;
        adaptor = [AVAssetWriterInputPixelBufferAdaptor assetWriterInputPixelBufferAdaptorWithAssetWriterInput:pictures sourcePixelBufferAttributes:@{(id)kCVPixelBufferPixelFormatTypeKey: @(kCVPixelFormatType_32BGRA), (id)kCVPixelBufferWidthKey: @(w * 4), (id)kCVPixelBufferHeightKey: @(h * 4)}];
        [writer addInput:pictures];
        if (![writer startWriting]) { fprintf(stderr, "The screen can't be recorded: %s\n", writer.error.localizedDescription.UTF8String); writer = nil; return; }
        [writer startSessionAtSourceTime:kCMTimeZero];
        started = CACurrentMediaTime();
        filmFrame(current);
    } else {
        filmFrame(current); // how long the last picture stayed
        AVAssetWriter *done = writer; writer = nil;
        [pictures markAsFinished];
        [done finishWritingWithCompletionHandler:^{
            printf("recorded %s\n", done.outputURL.path.UTF8String); fflush(stdout);
            if (done.status == AVAssetWriterStatusCompleted && window) [NSWorkspace.sharedWorkspace activateFileViewerSelectingURLs:@[done.outputURL]];
        }];
    }
    refresh();
}

// The frames of `record`, a third of the size of the screen, with their times.
static NSMutableArray<NSArray *> *film;
static CFTimeInterval filmStart, filmEnd;
static NSString *filmFolder;

static void keepFrame(IOSurfaceRef s) {
    IOSurfaceLock(s, kIOSurfaceLockReadOnly, NULL);
    size_t w = IOSurfaceGetWidth(s) / 3, h = IOSurfaceGetHeight(s) / 3, row = IOSurfaceGetBytesPerRow(s);
    const uint8_t *from = IOSurfaceGetBaseAddress(s);
    NSMutableData *data = [NSMutableData dataWithLength:w * h * 4]; uint8_t *to = data.mutableBytes;
    for (size_t y = 0; y < h; y++) for (size_t x = 0; x < w; x++) for (int c = 0; c < 4; c++) {
        int sum = 0;
        for (int j = 0; j < 3; j++) { const uint8_t *p = from + (y * 3 + j) * row + x * 12 + c; sum += p[0] + p[4] + p[8]; }
        to[(y * w + x) * 4 + c] = sum / 9;
    }
    IOSurfaceUnlock(s, kIOSurfaceLockReadOnly, NULL);
    [film addObject:@[@(CACurrentMediaTime() - filmStart), data, @(w), @(h)]];
}
static void saveFilm(void) {
    NSArray *all = film; film = nil;
    [NSFileManager.defaultManager createDirectoryAtPath:filmFolder withIntermediateDirectories:YES attributes:nil error:NULL];
    CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    for (NSArray *f in all) {
        NSMutableData *data = f[1]; size_t w = [f[2] unsignedLongValue], h = [f[3] unsignedLongValue];
        CGContextRef c = CGBitmapContextCreate(data.mutableBytes, w, h, 8, w * 4, space, kCGImageAlphaPremultipliedFirst | kCGBitmapByteOrder32Little);
        CGImageRef image = CGBitmapContextCreateImage(c);
        NSData *png = [[[NSBitmapImageRep alloc] initWithCGImage:image] representationUsingType:NSBitmapImageFileTypePNG properties:@{}];
        [png writeToFile:[filmFolder stringByAppendingFormat:@"/%05d.png", (int)round([f[0] doubleValue] * 1000)] atomically:NO];
        CGImageRelease(image); CGContextRelease(c);
    }
    CGColorSpaceRelease(space);
    printf("recorded %d frames %s\n", (int)all.count, filmFolder.UTF8String); fflush(stdout);
}

// MARK: - The screen in an IDE

static int port; // of `--serve`
static int viewer = -1; // its connection
static dispatch_queue_t sender;
static CIImage *over; // what covers the picture of the app, in points: the sensors, the signs of a device that folds
static int64_t latest = -1, encoding, next = -1; // the frames: the last one, how many are being sent, and the one after them

/** The app can draw into the buffer [i] again. */
static void release(int64_t i) { xpc_object_t r = message("shown", nil); xpc_dictionary_set_int64(r, "index", i); tell(r); }

/** In the order of the calls. A viewer that has left loses the rest. */
static void sendToViewer(int to, uint8_t type, NSData *payload) {
    uint32_t length = htonl((uint32_t)payload.length);
    NSMutableData *all = [NSMutableData dataWithBytes:&type length:1];
    [all appendBytes:&length length:4]; [all appendData:payload];
    for (size_t at = 0; at < all.length;) {
        ssize_t n = write(to, (char *)all.bytes + at, all.length - at);
        if (n <= 0) return;
        at += n;
    }
}

static void sendInfo(void) {
    if (viewer < 0 || !frames) return;
    int to = viewer;
    NSData *json = [NSJSONSerialization dataWithJSONObject:@{
        @"t": @"info", @"width": @(points.width), @"height": @(points.height), @"touches": @YES, @"device": deviceName, @"corner": @(folded == 2 ? 55 : corners),
        @"dark": @(dark), @"slow": @(slow), @"textSize": textSizes()[textSize], @"folds": folded ? @YES : @NO, @"away": absent ?: @"",
    } options:0 error:nil];
    dispatch_async(sender, ^{ sendToViewer(to, 2, json); });
}

/**
 * Sends the buffer [i], which the app leaves alone meanwhile when it is [held]. A picture takes most of a frame to compress:
 * two are at once, and leave in their order.
 */
static void sendFrame(int64_t i, BOOL held) {
    static CIContext *context; static CGColorSpaceRef space; static dispatch_queue_t compress;
    if (!context) {
        context = [CIContext contextWithOptions:@{kCIContextCacheIntermediates: @NO}]; space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
        compress = dispatch_queue_create("compress", dispatch_queue_attr_make_with_qos_class(DISPATCH_QUEUE_CONCURRENT, QOS_CLASS_USER_INTERACTIVE, 0));
    }
    encoding++;
    int to = viewer; NSArray *of = frames; CIImage *cover = over; NSSize size = points;
    __block NSData *jpeg;
    dispatch_semaphore_t done = dispatch_semaphore_create(0);
    dispatch_async(compress, ^{ @autoreleasepool {
        IOSurfaceRef s = (__bridge IOSurfaceRef)of[i];
        CGFloat w = IOSurfaceGetWidth(s), h = IOSurfaceGetHeight(s), k = MIN(0.75, 2000 / MAX(w, h));
        CIImage *image = [CIImage imageWithIOSurface:s options:@{kCIImageColorSpace: (__bridge id)space}];
        if (cover) image = [[cover imageByApplyingTransform:CGAffineTransformMakeScale(w / size.width / 3, h / size.height / 3)] imageByCompositingOverImage:image];
        image = [[image imageByApplyingTransform:CGAffineTransformMakeScale(k, k)] imageByCroppingToRect:CGRectMake(0, 0, floor(w * k), floor(h * k))];
        jpeg = [context JPEGRepresentationOfImage:image colorSpace:space options:@{(__bridge id)kCGImageDestinationLossyCompressionQuality: @0.8}];
        dispatch_semaphore_signal(done);
        dispatch_async(dispatch_get_main_queue(), ^{ if (held && of == frames) release(i); });
    } });
    dispatch_async(sender, ^{ @autoreleasepool {
        dispatch_semaphore_wait(done, DISPATCH_TIME_FOREVER);
        if (jpeg) sendToViewer(to, 1, jpeg);
        dispatch_async(dispatch_get_main_queue(), ^{
            encoding--;
            if (next >= 0) { int64_t n = next; next = -1; sendFrame(n, YES); }
        });
    } });
}

/** A viewer slower than the app misses frames, never the last one. */
static void showFrame(int64_t i) {
    latest = i;
    if (viewer < 0) return release(i);
    if (encoding < 2) return sendFrame(i, YES);
    if (next >= 0) release(next);
    next = i;
}

/** Draws again what covers the picture, three pixels to a point, and sends the screen with it. */
static void drawOver(void) {
    if (!port || !frames) return;
    size_t w = points.width * 3, h = points.height * 3;
    CGColorSpaceRef space = CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    CGContextRef c = CGBitmapContextCreate(NULL, w, h, 8, 0, space, (CGBitmapInfo)kCGImageAlphaPremultipliedLast);
    CGContextScaleCTM(c, 3, 3);
    for (CALayer *l in @[cover, column, hidden]) {
        if (l.hidden) continue;
        CGContextSaveGState(c); CGContextTranslateCTM(c, l.frame.origin.x, l.frame.origin.y); [l renderInContext:c]; CGContextRestoreGState(c);
    }
    CGImageRef image = CGBitmapContextCreateImage(c);
    over = [CIImage imageWithCGImage:image];
    CGImageRelease(image); CGContextRelease(c); CGColorSpaceRelease(space);
    if (viewer >= 0 && !encoding && latest >= 0) sendFrame(latest, NO);
}

static void run(NSString *line);

static void heard(NSDictionary *m) {
    static dispatch_queue_t commands; if (!commands) commands = dispatch_queue_create("commands", DISPATCH_QUEUE_SERIAL);
    static BOOL down;
    NSString *t = m[@"t"], *s = [m[@"s"] isKindOfClass:NSString.class] ? m[@"s"] : @"";
    CGPoint p = CGPointMake([m[@"x"] doubleValue], [m[@"y"] doubleValue]);
    void (^onMain)(void (^)(void)) = ^(void (^work)(void)) { dispatch_sync(dispatch_get_main_queue(), work); };
    if ([t isEqual:@"down"]) onMain(^{ if (absent) [view goBack:nil]; else { down = YES; touch(@"down", p); } });
    else if ([t isEqual:@"move"]) onMain(^{ if (down) touch(@"move", p); });
    else if ([t isEqual:@"up"]) onMain(^{ if (down) touch(@"up", p); down = NO; });
    else if ([t isEqual:@"scroll"]) {
        __block BOOL away; onMain(^{ away = absent != nil || down; });
        if (away) return;
        touch(@"down", p);
        for (int i = 1; i <= 8; i++) { usleep(8000); touch(@"move", CGPointMake(p.x - [m[@"dx"] doubleValue] * i / 8, p.y - [m[@"dy"] doubleValue] * i / 8)); }
        usleep(8000); touch(@"up", CGPointMake(p.x - [m[@"dx"] doubleValue], p.y - [m[@"dy"] doubleValue]));
    }
    else if ([t isEqual:@"text"]) tell(message("text", s));
    else if ([t isEqual:@"backspace"] || ([t isEqual:@"key"] && [m[@"usage"] intValue] == 0x2A)) tell(message("backspace", nil));
    else if ([t isEqual:@"button"] && [m[@"name"] isEqual:@"home"]) onMain(^{ [view home:nil]; });
    else if ([t isEqual:@"screenshot"]) onMain(^{
        sending = [NSTemporaryDirectory() stringByAppendingPathComponent:[NSString stringWithFormat:@"simulator-%@.png", NSUUID.UUID.UUIDString]];
        tell(message("screenshot", sending));
    });
    else if ([t isEqual:@"command"]) dispatch_async(commands, ^{ run(s); });
}

/** One viewer at a time: the last one that came. */
static void serveScreen(void) {
    sender = dispatch_queue_create("sender", dispatch_queue_attr_make_with_qos_class(DISPATCH_QUEUE_SERIAL, QOS_CLASS_USER_INTERACTIVE, 0));
    int server = socket(AF_INET, SOCK_STREAM, 0), yes = 1;
    setsockopt(server, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof yes);
    struct sockaddr_in here = {.sin_len = sizeof here, .sin_family = AF_INET, .sin_port = htons(port), .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    if (bind(server, (struct sockaddr *)&here, sizeof here) || listen(server, 4)) fail([NSString stringWithFormat:@"The port %d can't be listened on: %s", port, strerror(errno)]);
    [NSThread detachNewThreadWithBlock:^{
        for (;;) {
            int c = accept(server, NULL, NULL);
            if (c < 0) continue;
            setsockopt(c, SOL_SOCKET, SO_NOSIGPIPE, &yes, sizeof yes); setsockopt(c, IPPROTO_TCP, 1 /* TCP_NODELAY */, &yes, sizeof yes);
            dispatch_async(dispatch_get_main_queue(), ^{
                if (viewer >= 0) shutdown(viewer, SHUT_RDWR);
                viewer = c; sendInfo();
                if (!encoding && latest >= 0) sendFrame(latest, NO);
            });
            [NSThread detachNewThreadWithBlock:^{
                FILE *in = fdopen(dup(c), "r"); char *line = NULL; size_t n = 0;
                while (getline(&line, &n, in) > 0) @autoreleasepool {
                    id m = [NSJSONSerialization JSONObjectWithData:[NSData dataWithBytes:line length:strlen(line)] options:0 error:nil];
                    if ([m isKindOfClass:NSDictionary.class]) heard(m);
                }
                free(line); fclose(in);
                // Closed once nothing more is written to it: its number may be another file's afterwards.
                dispatch_async(dispatch_get_main_queue(), ^{ if (viewer == c) viewer = -1; dispatch_async(sender, ^{ close(c); }); });
            }];
        }
    }];
    printf("simulator: listening on %d\n", port); fflush(stdout);
}

static void received(xpc_object_t m) {
    NSString *kind = @(xpc_dictionary_get_string(m, "kind"));
    if ([kind isEqual:@"screen"]) {
        NSMutableArray *list = [NSMutableArray new];
        xpc_object_t surfaces = xpc_dictionary_get_value(m, "surfaces");
        for (size_t i = 0; i < xpc_array_get_count(surfaces); i++) {
            IOSurfaceRef s = IOSurfaceLookupFromXPCObject(xpc_array_get_value(surfaces, i));
            if (s) [list addObject:CFBridgingRelease(s)];
        }
        if (list.count < 3) fail(@"The screen of the app can't be shared.");
        if (!frames) dispatch_semaphore_signal(ready);
        frames = list; latest = next = -1;
        points = NSMakeSize(xpc_dictionary_get_double(m, "width"), xpc_dictionary_get_double(m, "height"));
        held = xpc_dictionary_get_int64(m, "orientation") ?: 1; folded = xpc_dictionary_get_int64(m, "fold");
        fitWindow();
    } else if ([kind isEqual:@"frame"]) {
        static int64_t shown = -1; static NSArray *of;
        int64_t i = xpc_dictionary_get_int64(m, "index");
        if (film && CACurrentMediaTime() < filmEnd) keepFrame((__bridge IOSurfaceRef)frames[i]);
        current = (__bridge IOSurfaceRef)frames[i];
        filmFrame(current);
        [CATransaction begin]; [CATransaction setDisableActions:YES];
        glass.contents = frames[i];
        [CATransaction commit];
        // The buffer that was on the window can be drawn into again.
        if (port) showFrame(i);
        else if (headless) release(i);
        else if (shown >= 0 && of == frames && shown != i) release(shown);
        shown = i; of = frames;
    } else if ([kind isEqual:@"tree"]) {
        size_t n = 0; const void *bytes = xpc_dictionary_get_data(m, "json", &n);
        NSData *json = [NSData dataWithBytes:bytes length:n]; int to = viewer;
        if (to >= 0) dispatch_async(sender, ^{ sendToViewer(to, 4, json); });
        else { printf("tree %.*s\n", (int)n, (const char *)bytes); fflush(stdout); }
    } else if ([kind isEqual:@"screenshot"] && [copying isEqual:@(xpc_dictionary_get_string(m, "name"))]) {
        NSData *png = [NSData dataWithContentsOfFile:copying];
        if (png) { [NSPasteboard.generalPasteboard clearContents]; [NSPasteboard.generalPasteboard setData:png forType:NSPasteboardTypePNG]; }
        [NSFileManager.defaultManager removeItemAtPath:copying error:nil]; copying = nil;
    } else if ([kind isEqual:@"screenshot"] && [sending isEqual:@(xpc_dictionary_get_string(m, "name"))]) {
        NSData *png = [NSData dataWithContentsOfFile:sending] ?: [NSData data]; int to = viewer;
        [NSFileManager.defaultManager removeItemAtPath:sending error:nil]; sending = nil;
        if (to >= 0) dispatch_async(sender, ^{ sendToViewer(to, 3, png); });
    } else if ([kind isEqual:@"screenshot"]) {
        printf("screenshot %s %s\n", xpc_dictionary_get_bool(m, "ok") ? "saved" : "failed", xpc_dictionary_get_string(m, "name")); fflush(stdout);
        dispatch_semaphore_signal(saved);
    }
}

/** Where Xcode describes the devices of its simulators. */
static NSString *profiles(void) { return @"/Library/Developer/CoreSimulator/Profiles/DeviceTypes"; }

static NSMenuItem *item(NSString *title, SEL action, NSString *key, NSEventModifierFlags flags) {
    NSMenuItem *i = [[NSMenuItem alloc] initWithTitle:title action:action keyEquivalent:key];
    i.keyEquivalentModifierMask = flags;
    return i;
}

static NSMenuItem *tagged(NSMenuItem *i, NSInteger tag) { i.tag = tag; return i; }
static NSMenuItem *group(NSString *title, NSArray<NSMenuItem *> *items) {
    NSMenu *menu = [[NSMenu alloc] initWithTitle:title];
    for (NSMenuItem *i in items) [menu addItem:i];
    NSMenuItem *holder = [[NSMenuItem alloc] initWithTitle:title action:nil keyEquivalent:@""]; holder.submenu = menu;
    return holder;
}

/** The devices of Xcode the runtime knows, the newest first: iPhones, then iPads. */
static NSArray<NSMenuItem *> *deviceItems(void) {
    NSString *version = environment[@"SIMULATOR_RUNTIME_VERSION"];
    NSMutableArray *phones = [NSMutableArray new], *pads = [NSMutableArray new], *all = [NSMutableArray new];
    for (NSString *f in [NSFileManager.defaultManager contentsOfDirectoryAtPath:profiles() error:nil]) {
        if (![f hasPrefix:@"iPhone"] && ![f hasPrefix:@"iPad"]) continue;
        NSDictionary *p = [NSDictionary dictionaryWithContentsOfFile:[NSString stringWithFormat:@"%@/%@/Contents/Resources/profile.plist", profiles(), f]];
        NSString *most = p[@"maxRuntimeVersion"], *least = p[@"minRuntimeVersion"];
        if (!p || [f containsString:@"(16GB)"] || (most && [version compare:most options:NSNumericSearch] == NSOrderedDescending) || (least && [version compare:least options:NSNumericSearch] == NSOrderedAscending)) continue;
        [[f hasPrefix:@"iPad"] ? pads : phones addObject:@[f.stringByDeletingPathExtension, p[@"modelIdentifier"] ?: @""]];
    }
    for (NSMutableArray *kind in @[phones, pads]) {
        [kind sortUsingComparator:^NSComparisonResult(NSArray *a, NSArray *b) { return [b[1] compare:a[1] options:NSNumericSearch]; }];
        NSMutableArray *items = [NSMutableArray new];
        for (NSArray *d in kind) [items addObject:item(d[0], @selector(chooseDevice:), @"", 0)];
        [all addObject:group(kind == phones ? @"iPhone" : @"iPad", items)];
    }
    return all;
}

static NSArray<NSMenuItem *> *textItems(void) {
    NSArray *names = @[@"Extra Small", @"Small", @"Medium", @"Large (Default)", @"Extra Large", @"Extra Extra Large", @"Extra Extra Extra Large", @"Accessibility 1", @"Accessibility 2", @"Accessibility 3", @"Accessibility 4", @"Accessibility 5"];
    NSMutableArray *items = [NSMutableArray new];
    for (NSUInteger i = 0; i < names.count; i++) [items addObject:tagged(item(names[i], @selector(resizeText:), @"", 0), i)];
    return items;
}

/** The app starts again on another device, in this window's place. */
static void showDevice(NSString *name) {
    NSMutableArray *all = [NSProcessInfo.processInfo.arguments mutableCopy];
    void (^set)(NSString *, NSString *) = ^(NSString *key, NSString *value) {
        NSUInteger i = [all indexOfObject:key];
        if (i != NSNotFound) all[i + 1] = value; else [all addObjectsFromArray:@[key, value]];
    };
    set(@"--device", name); set(@"--style", dark ? @"dark" : @"light");
    if (window) set(@"--at", [NSString stringWithFormat:@"%.0f,%.0f", NSMinX(window.frame), NSMaxY(window.frame)]);
    again = all;
    window.title = [name stringByAppendingString:@"…"];
    dispatch_async(dispatch_get_global_queue(0, 0), ^{ quit(0); });
}

@interface SideButton : NSButton @property(copy) BOOL (^on)(void); @property(strong) NSLayoutConstraint *tall; @end
@implementation SideButton
- (BOOL)acceptsFirstMouse:(NSEvent *)e { return YES; }
- (void)drop:(id)sender {
    NSMenu *menu = [NSMenu new];
    if (self.tag == 1) for (NSMenuItem *kind in deviceItems()) {
        if (menu.numberOfItems) [menu addItem:NSMenuItem.separatorItem];
        for (NSMenuItem *i in kind.submenu.itemArray.copy) { [kind.submenu removeItem:i]; [menu addItem:i]; }
    } else for (NSMenuItem *i in textItems()) [menu addItem:i];
    for (NSMenuItem *i in menu.itemArray) i.target = view;
    [menu popUpMenuPositioningItem:nil atLocation:NSMakePoint(0, self.bounds.size.height + 4) inView:self];
}
@end

static NSStackView *makeButtons(void) {
    NSArray *all = @[
        @[@"iphone", @"Device", @"drop:", @1], @[@"book", @"Fold or unfold", @"fold:"], @[@"rotate.left", @"Rotate left", @"rotateLeft:"], @[@"rotate.right", @"Rotate right", @"rotateRight:"], @[],
        @[@"house", @"Home: the app goes to the background, and comes back", @"home:"], @[@"lock", @"Lock", @"lock:"], @[@"iphone.radiowaves.left.and.right", @"Shake", @"shake:"], @[],
        @[@"moon", @"Dark appearance", @"toggleStyle:"], @[@"textformat.size", @"Text size", @"drop:", @2], @[@"tortoise", @"Slow animations", @"toggleSlow:"], @[],
        @[@"doc.on.doc", @"Copy the screen", @"copyScreen:"], @[@"camera", @"Save the screen on the desktop", @"saveScreen:"], @[@"record.circle", @"Record the screen, on the desktop", @"record:"],
    ];
    NSStackView *stack = [NSStackView new]; stack.orientation = NSUserInterfaceLayoutOrientationVertical; stack.spacing = 4;
    NSView *last;
    for (NSArray *a in all) {
        if (!a.count) { [stack setCustomSpacing:16 afterView:last]; continue; }
        SideButton *b = [SideButton buttonWithImage:[NSImage imageWithSystemSymbolName:a[0] accessibilityDescription:a[1]] ?: [NSImage new] target:view action:NSSelectorFromString(a[2])];
        b.toolTip = a[1]; b.bordered = NO; b.contentTintColor = NSColor.secondaryLabelColor; b.symbolConfiguration = [NSImageSymbolConfiguration configurationWithPointSize:15 weight:NSFontWeightRegular];
        if (a.count > 3) { b.tag = [a[3] integerValue]; b.target = b; }
        if ([a[2] isEqual:@"toggleStyle:"]) b.on = ^BOOL { return dark; };
        if ([a[2] isEqual:@"toggleSlow:"]) b.on = ^BOOL { return slow; };
        if ([a[2] isEqual:@"record:"]) b.on = ^BOOL { return recording(); };
        [b.widthAnchor constraintEqualToConstant:SIDE - 8].active = YES;
        b.tall = [b.heightAnchor constraintEqualToConstant:26]; b.tall.active = YES;
        [stack addArrangedSubview:b]; last = b;
    }
    return stack;
}

/** The buttons closer to each other, for a screen on its side. */
static void tighten(BOOL low) {
    NSStackView *stack = (NSStackView *)buttons;
    stack.spacing = low ? 0 : 4;
    NSUInteger n = 0;
    for (SideButton *b in stack.arrangedSubviews) {
        b.tall.constant = low ? 23 : 26;
        if (++n == 4 || n == 7 || n == 10) [stack setCustomSpacing:low ? 8 : 16 afterView:b];
    }
    [stack layoutSubtreeIfNeeded];
}

/** The buttons of what is on are in the colour of the Mac. */
static void refresh(void) {
    for (SideButton *b in ((NSStackView *)buttons).arrangedSubviews) if (b.on) b.contentTintColor = b.on() ? NSColor.controlAccentColor : NSColor.secondaryLabelColor;
    sendInfo();
}

static CATextLayer *words(NSColor *color, CGFloat weight) {
    CATextLayer *l = [CATextLayer layer];
    l.font = (__bridge CFTypeRef)[NSFont systemFontOfSize:17 weight:weight]; l.foregroundColor = color.CGColor; l.alignmentMode = kCAAlignmentCenter; l.contentsScale = 2;
    return l;
}

/** The screen of the device, for a window or a viewer. */
static void makeScreen(NSString *title) {
    view = [[ScreenView alloc] initWithFrame:(NSRect){NSZeroPoint, points}];
    view.wantsLayer = YES;
    view.layer.backgroundColor = NSColor.blackColor.CGColor;
    glass = [CALayer layer];
    glass.masksToBounds = YES;
    glass.cornerCurve = kCACornerCurveContinuous;
    hidden = [CALayer layer];
    hidden.backgroundColor = NSColor.blackColor.CGColor;
    hidden.cornerCurve = kCACornerCurveContinuous;
    [glass addSublayer:hidden];
    [view.layer addSublayer:glass];
    cover = [CALayer layer]; coverTitle = words(NSColor.whiteColor, NSFontWeightSemibold); coverTitle.string = title; coverHint = words([NSColor colorWithWhite:1 alpha:0.7], NSFontWeightRegular);
    [cover addSublayer:coverTitle]; [cover addSublayer:coverHint];
    column = [CALayer layer]; hour = words(NSColor.blackColor, NSFontWeightSemibold); signs = [CALayer layer];
    for (int i = 0; i < 3; i++) [signs addSublayer:[CALayer layer]];
    [column addSublayer:hour]; [column addSublayer:signs];
    for (CALayer *l in @[cover, column]) [glass insertSublayer:l below:hidden];
    [NSTimer scheduledTimerWithTimeInterval:5 repeats:YES block:^(NSTimer *_) { if (folded) placeGlass(); }];
}

static void openWindow(NSString *title, NSString *place) {
    [NSApp setActivationPolicy:NSApplicationActivationPolicyRegular];
    window = [[NSWindow alloc] initWithContentRect:(NSRect){NSZeroPoint, points} styleMask:NSWindowStyleMaskTitled | NSWindowStyleMaskClosable | NSWindowStyleMaskMiniaturizable | NSWindowStyleMaskResizable backing:NSBackingStoreBuffered defer:NO];
    window.title = title;
    makeScreen(title);
    FrameView *all = [[FrameView alloc] initWithFrame:(NSRect){NSZeroPoint, points}];
    buttons = makeButtons();
    [all addSubview:view]; [all addSubview:buttons];
    window.contentView = all; window.delegate = all;
    window.releasedWhenClosed = NO;
    [window center];
    NSArray<NSString *> *at = [place componentsSeparatedByString:@","];
    if (at.count == 2) [window setFrameTopLeftPoint:NSMakePoint(at[0].doubleValue, at[1].doubleValue)];
    fitWindow();
    if (at.count != 2) [window center];

    NSEventModifierFlags command = NSEventModifierFlagCommand, shift = command | NSEventModifierFlagShift, option = command | NSEventModifierFlagOption;
    NSMenu *bar = [NSMenu new];
    NSArray *menus = @[
        group(title, @[item([@"Quit " stringByAppendingString:title], @selector(terminate:), @"q", command)]),
        group(@"File", @[item(@"Save Screen", @selector(saveScreen:), @"s", command), item(@"Copy Screen", @selector(copyScreen:), @"c", shift), item(@"Record Screen", @selector(record:), @"r", command),
            NSMenuItem.separatorItem, item(@"Close", @selector(performClose:), @"w", command)]),
        group(@"Edit", @[item(@"Paste", @selector(paste:), @"v", command)]),
        group(@"Device", [deviceItems() arrayByAddingObjectsFromArray:@[NSMenuItem.separatorItem, item(@"Fold or Unfold", @selector(fold:), @"f", shift),
            item(@"Rotate Left", @selector(rotateLeft:), @"\uF702", command), item(@"Rotate Right", @selector(rotateRight:), @"\uF703", command), item(@"Shake", @selector(shake:), @"z", command | NSEventModifierFlagControl),
            NSMenuItem.separatorItem, item(@"Home", @selector(home:), @"h", shift), item(@"Lock", @selector(lock:), @"l", command)]]),
        group(@"Features", @[item(@"Dark Appearance", @selector(toggleStyle:), @"a", shift), group(@"Text Size", textItems()),
            tagged(item(@"Larger Text", @selector(resizeText:), @"=", option), 201), tagged(item(@"Smaller Text", @selector(resizeText:), @"-", option), 199)]),
        group(@"Debug", @[item(@"Slow Animations", @selector(toggleSlow:), @"t", command)]),
        group(@"Window", @[tagged(item(@"Actual Size", @selector(resizeWindow:), @"1", command), 1), tagged(item(@"Fit the Display", @selector(resizeWindow:), @"0", command), 0),
            tagged(item(@"Zoom In", @selector(resizeWindow:), @"=", command), 2), tagged(item(@"Zoom Out", @selector(resizeWindow:), @"-", command), 3), NSMenuItem.separatorItem, item(@"Stay on Top", @selector(stayOnTop:), @"", 0)]),
    ];
    for (NSMenuItem *m in menus) [bar addItem:m];
    NSApp.mainMenu = bar;
    [NSNotificationCenter.defaultCenter addObserverForName:NSApplicationWillTerminateNotification object:nil queue:nil usingBlock:^(NSNotification *_) { quit(0); }];
    [window makeKeyAndOrderFront:nil];
    [window makeFirstResponder:view];
    [NSApp activateIgnoringOtherApps:YES];
}

// MARK: - The commands

static NSString *absolute(NSString *path) {
    return (path.absolutePath ? path : [NSFileManager.defaultManager.currentDirectoryPath stringByAppendingPathComponent:path]).stringByStandardizingPath;
}

static void run(NSString *line) {
    NSArray<NSString *> *w = [line componentsSeparatedByString:@" "];
    NSString *rest = w.count > 1 ? [line substringFromIndex:w[0].length + 1] : @"";
    CGPoint (^at)(NSUInteger) = ^(NSUInteger i) { return CGPointMake(w[i].doubleValue, w[i + 1].doubleValue); };
    if ([w[0] isEqual:@"tap"] && w.count >= 3) { touch(@"down", at(1)); usleep(60000); touch(@"up", at(1)); }
    else if ([w[0] isEqual:@"drag"] && w.count >= 5) {
        CGPoint a = at(1), b = at(3); int steps = MAX(2, (w.count > 5 ? w[5].intValue : 300) / 16);
        touch(@"down", a);
        for (int i = 1; i <= steps; i++) { usleep(16000); touch(@"move", CGPointMake(a.x + (b.x - a.x) * i / steps, a.y + (b.y - a.y) * i / steps)); }
        touch(@"up", b);
    }
    // The frames shown from now on, for so many milliseconds, while the next commands run.
    else if ([w[0] isEqual:@"record"] && w.count >= 3) {
        NSString *folder = absolute([[w subarrayWithRange:NSMakeRange(1, w.count - 2)] componentsJoinedByString:@" "]); double time = w.lastObject.doubleValue / 1000;
        dispatch_async(dispatch_get_main_queue(), ^{
            if (film) return;
            filmFolder = folder; filmStart = CACurrentMediaTime(); filmEnd = filmStart + time; film = [NSMutableArray new];
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, time * NSEC_PER_SEC), dispatch_get_main_queue(), ^{ saveFilm(); });
        });
    }
    else if ([w[0] isEqual:@"wait"]) usleep(rest.intValue * 1000);
    else if ([w[0] isEqual:@"quit"]) quit(0);
    else if ([w[0] isEqual:@"screenshot"] && rest.length) {
        while (!dispatch_semaphore_wait(saved, DISPATCH_TIME_NOW)); // those of the menu
        tell(message("screenshot", absolute(rest)));
        dispatch_semaphore_wait(saved, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC));
    }
    else if ([w[0] isEqual:@"device"] && rest.length) {
        if (![NSFileManager.defaultManager fileExistsAtPath:[NSString stringWithFormat:@"%@/%@.simdevicetype", profiles(), rest]]) { fprintf(stderr, "Xcode has no device \"%s\"\n", rest.UTF8String); return; }
        dispatch_async(dispatch_get_main_queue(), ^{ showDevice(rest); });
        for (;;) pause(); // the next commands are for the next device
    }
    // Those the window follows too.
    else if (!headless && [@[@"home", @"back", @"lock", @"slow", @"style"] containsObject:w[0]]) dispatch_sync(dispatch_get_main_queue(), ^{
        if ([w[0] isEqual:@"style"]) { if (dark != [rest isEqual:@"dark"]) [view toggleStyle:nil]; }
        else if ([w[0] isEqual:@"slow"]) { if (slow != [rest isEqual:@"on"]) [view toggleSlow:nil]; }
        else if ([w[0] isEqual:@"back"] == (absent != nil)) [w[0] isEqual:@"lock"] ? [view lock:nil] : [view home:nil];
    });
    else if (!headless && [w[0] isEqual:@"textsize"] && [textSizes() containsObject:rest]) dispatch_sync(dispatch_get_main_queue(), ^{ [view resizeText:tagged([NSMenuItem new], [textSizes() indexOfObject:rest])]; });
    else if ([@[@"text", @"backspace", @"style", @"rotate", @"fold", @"textsize", @"slow", @"shake", @"home", @"back", @"open", @"windows", @"tree"] containsObject:w[0]]) tell(message(w[0].UTF8String, rest));
    else if (line.length) fprintf(stderr, "unknown command: %s\n", line.UTF8String);
}

/** The integrated screen, in the capabilities of a device: `displays` lists them all. */
static NSDictionary *canvasOf(NSDictionary *can) {
    for (id o in can.allValues) if ([o isKindOfClass:NSArray.class]) for (id d in (NSArray *)o)
        if ([d isKindOfClass:NSDictionary.class] && [d[@"displayType"] isEqual:@"integrated"]) return d;
    return nil;
}

/**
 * The safe area of a device in portrait, which SpringBoard gives the apps and no profile has: the status bar around the
 * sensors, and the home indicator.
 */
static void safeArea(NSSize s, BOOL pad, BOOL button, CGFloat corner, CGFloat *top, CGFloat *bottom) {
    if (s.width == 466 && s.height == 678) { *top = 0; *bottom = 34; return; } // the iPhone Duo: see [areas] of the device
    *bottom = pad ? 20 : button ? 0 : 34;
    if (pad) { *top = 32; return; }
    NSDictionary *tops = @{@"402": @62, @"440": @62, @"420": @68, @"393": @59, @"430": @59, @"390": @47, @"428": @47, @"375": corner == 44 ? @50 : @44, @"414": corner > 40 ? @48 : @44};
    *top = button ? 20 : [tops[[NSString stringWithFormat:@"%.0f", s.width]] doubleValue] ?: 62;
}

/**
 * What the camera and the sensors hide of the screen, in portrait: the island or the notch, as SpringBoard describes it.
 * No profile has it: this is what puts the status bar where it is in the simulator of Xcode, to the pixel.
 */
static NSRect sensorArea(NSDictionary *profile, NSDictionary *can, CGFloat scale, CGFloat top) {
    if (!profile[@"sensorBarImage"]) return NSZeroRect;
    if (points.width == 466 && points.height == 678) return NSMakeRect(399 + 2 / 3.0, 29 + 1 / 3.0, 37, 37);
    int width = points.width; CGFloat corner = [can[@"DeviceCornerRadius"] doubleValue], y = 0, w, h;
    if ([can[@"DeviceSupportsDynamicIsland"] boolValue]) {
        w = [profile[@"modelIdentifier"] hasPrefix:@"iPhone19,"] ? 94 + 2 / 3.0 : width < 420 ? 124 + 2 / 3.0 : 125; h = 36 + 2 / 3.0;
        y = width == 393 || width == 430 ? 11 + 1 / 3.0 : top - 48;
    } else if (width == 375 && corner == 44) { w = 174; h = 37 + 2 / 3.0; }
    else if (width == 375 || (width == 414 && scale == 3)) { w = 209; h = 30; }
    else if (width == 414) { w = 226; h = 32; }
    else { w = 161; h = 33 + 2 / 3.0; }
    return NSMakeRect((points.width - w) / 2, y, w, h);
}

/** The languages and the region of the simulator: those of the Mac, or [language] with its region. */
static void speak(NSString *language) {
    NSString *file = [data stringByAppendingPathComponent:@"Library/Preferences/.GlobalPreferences.plist"];
    NSMutableDictionary *p = [NSMutableDictionary dictionaryWithContentsOfFile:file] ?: [NSMutableDictionary new];
    for (NSString *k in @[@"AppleLocale", @"AppleLanguages", @"AppleICUForce24HourTime", @"AppleICUForce12HourTime"]) p[k] = [NSUserDefaults.standardUserDefaults objectForKey:k];
    if (language.length) { p[@"AppleLanguages"] = @[language]; p[@"AppleLocale"] = [language stringByReplacingOccurrencesOfString:@"-" withString:@"_"]; }
    [p writeToFile:file atomically:YES];
}

/** The files of the newest iOS runtime of Xcode. */
static NSString *newestRuntime(void) {
    // Xcode takes a third of a second to answer: what it said last holds as long as its runtimes are the same.
    NSString *folder = [NSHomeDirectory() stringByAppendingPathComponent:@".compose-swiftui/simulator"], *file = [folder stringByAppendingPathComponent:@"newest.txt"], *stamp = @"";
    for (NSString *path in @[@"Images/images.plist", @"Volumes", @"Profiles/Runtimes"]) {
        struct stat s;
        BOOL there = !stat([@"/Library/Developer/CoreSimulator/" stringByAppendingString:path].fileSystemRepresentation, &s);
        stamp = [stamp stringByAppendingFormat:@"%lld ", there ? (long long)s.st_mtimespec.tv_sec : 0];
    }
    NSArray<NSString *> *kept = [[NSString stringWithContentsOfFile:file encoding:NSUTF8StringEncoding error:nil] componentsSeparatedByString:@"\n"];
    if (kept.count == 2 && [kept[0] isEqual:stamp] && [NSFileManager.defaultManager fileExistsAtPath:kept[1]]) return kept[1];
    NSTask *list = [NSTask new]; NSPipe *out = [NSPipe pipe];
    list.executableURL = [NSURL fileURLWithPath:@"/usr/bin/xcrun"]; list.arguments = @[@"simctl", @"list", @"runtimes", @"-j"];
    list.standardOutput = out; list.standardInput = NSFileHandle.fileHandleWithNullDevice;
    if (![list launchAndReturnError:nil]) return nil;
    NSData *json = [out.fileHandleForReading readDataToEndOfFile]; [list waitUntilExit];
    NSDictionary *best;
    for (NSDictionary *r in json.length ? [NSJSONSerialization JSONObjectWithData:json options:0 error:nil][@"runtimes"] : @[])
        if ([r[@"platform"] isEqual:@"iOS"] && [r[@"isAvailable"] boolValue] && r[@"runtimeRoot"] && (!best || [r[@"version"] compare:best[@"version"] options:NSNumericSearch] == NSOrderedDescending)) best = r;
    if (best) {
        [NSFileManager.defaultManager createDirectoryAtPath:folder withIntermediateDirectories:YES attributes:nil error:nil];
        [[NSString stringWithFormat:@"%@\n%@", stamp, best[@"runtimeRoot"]] writeToFile:file atomically:YES encoding:NSUTF8StringEncoding error:nil];
    }
    return best[@"runtimeRoot"];
}

int main(int argc, const char **argv) {
    @autoreleasepool {
        if (argc == 3 && !strcmp(argv[2], "--devices")) {
            NSString *files = strcmp(argv[1], "newest") ? @(argv[1]) : newestRuntime();
            NSString *version = [NSDictionary dictionaryWithContentsOfFile:[files stringByAppendingString:@"/System/Library/CoreServices/SystemVersion.plist"]][@"ProductVersion"];
            if (!version) { fprintf(stderr, "Xcode has no iOS simulator runtime. Install one in Xcode > Settings > Components.\n"); return 1; }
            environment = [@{@"SIMULATOR_RUNTIME_VERSION": version} mutableCopy];
            for (NSMenuItem *kind in deviceItems()) for (NSMenuItem *i in kind.submenu.itemArray) printf("%s\n", i.title.UTF8String);
            return 0;
        }
        if (argc < 4) {
            fprintf(stderr, "usage: SimulatorHost <runtime root> <device library> <app> [--device <name>] [--style light|dark] [--language <code>] [--data <directory>] [--headless | --serve <port>] [--env NAME=VALUE]...\n");
            return 2;
        }
        root = strcmp(argv[1], "newest") ? @(argv[1]) : newestRuntime(); library = absolute(@(argv[2]));
        if (!root) { fprintf(stderr, "Xcode has no iOS simulator runtime. Install one in Xcode > Settings > Components.\n"); return 1; }
        NSString *bundle = absolute(@(argv[3])), *device = @"iPhone 17", *style = @"light", *language = @"", *place = @"";
        NSMutableDictionary *extra = [NSMutableDictionary new];
        for (int i = 4; i < argc; i++) {
            NSString *a = @(argv[i]), *v = i + 1 < argc ? @(argv[i + 1]) : @"";
            if ([a isEqual:@"--headless"]) { headless = YES; continue; }
            if ([a isEqual:@"--device"]) device = v;
            else if ([a isEqual:@"--style"]) style = v;
            else if ([a isEqual:@"--language"]) language = v;
            else if ([a isEqual:@"--serve"]) port = v.intValue;
            else if ([a isEqual:@"--at"]) place = v; // the top left corner of the window
            else if ([a isEqual:@"--data"]) data = absolute(v);
            else if ([a isEqual:@"--env"]) { NSRange r = [v rangeOfString:@"="]; if (r.length) extra[[v substringToIndex:r.location]] = [v substringFromIndex:r.location + 1]; }
            else { fprintf(stderr, "unknown option: %s\n", argv[i]); return 2; }
            i++;
        }
        NSDictionary *info = [NSDictionary dictionaryWithContentsOfFile:[bundle stringByAppendingPathComponent:@"Info.plist"]];
        if (!info[@"CFBundleExecutable"]) { fprintf(stderr, "not an app: %s\n", bundle.UTF8String); return 2; }
        NSString *program = [bundle stringByAppendingPathComponent:info[@"CFBundleExecutable"]];
        NSString *title = info[@"CFBundleDisplayName"] ?: info[@"CFBundleName"] ?: info[@"CFBundleExecutable"];

        NSString *resources = [NSString stringWithFormat:@"%@/%@.simdevicetype/Contents/Resources", profiles(), device];
        NSDictionary *profile = [NSDictionary dictionaryWithContentsOfFile:[resources stringByAppendingPathComponent:@"profile.plist"]];
        NSString *capabilities = [resources stringByAppendingPathComponent:@"capabilities.plist"];
        NSDictionary *can = [NSDictionary dictionaryWithContentsOfFile:capabilities][@"capabilities"], *display = can[@"ScreenDimensionsCapability"];
        if (!profile || !display) {
            NSMutableArray *names = [NSMutableArray new];
            for (NSString *f in [NSFileManager.defaultManager contentsOfDirectoryAtPath:profiles() error:nil]) if ([f hasPrefix:@"iP"]) [names addObject:f.stringByDeletingPathExtension];
            fprintf(stderr, "Xcode has no device \"%s\". It has: %s\n", device.UTF8String, [names componentsJoinedByString:@", "].UTF8String);
            return 2;
        }
        CGFloat scale = [display[@"main-screen-scale"] doubleValue], top, bottom;
        NSString *width = [display[@"main-screen-width"] stringValue], *height = [display[@"main-screen-height"] stringValue];
        BOOL pad = [can[@"idiom"] isEqual:@"pad"];
        // An iPhone mini draws on the canvas of a larger iPhone.
        NSDictionary *canvas = canvasOf(can);
        deviceName = device;
        CGFloat ratio = [canvas[@"canvasWidth"] doubleValue] > 0 ? [canvas[@"canvasWidth"] doubleValue] / width.doubleValue : 1;
        points = ratio == 1 ? NSMakeSize(round(width.doubleValue / scale), round(height.doubleValue / scale)) : NSMakeSize([canvas[@"canvasWidth"] doubleValue] / scale, [canvas[@"canvasHeight"] doubleValue] / scale);
        safeArea(points, pad, [can[@"HomeButtonType"] intValue] != 2, [can[@"DeviceCornerRadius"] doubleValue], &top, &bottom);
        corners = [can[@"DeviceCornerRadius"] doubleValue];
        sensors = sensorArea(profile, can, scale, top);
        dark = [style isEqual:@"dark"];

        if (!data) data = [NSTemporaryDirectory() stringByAppendingPathComponent:[@"compose-swiftui-simulator/" stringByAppendingString:info[@"CFBundleIdentifier"] ?: title]];
        for (NSString *d in @[@"tmp", @"var/run", @"Library/Caches", @"Library/Preferences", @"Library/Application Support", @"Documents"]) [NSFileManager.defaultManager createDirectoryAtPath:[data stringByAppendingPathComponent:d] withIntermediateDirectories:YES attributes:nil error:nil];
        speak(language);
        NSDictionary *system = [NSDictionary dictionaryWithContentsOfFile:[root stringByAppendingString:@"/System/Library/CoreServices/SystemVersion.plist"]];
        environment = [@{
            @"PATH": @"/usr/bin:/bin", @"USER": NSUserName(), @"HOME": data, @"CFFIXED_USER_HOME": data, @"TMPDIR": [data stringByAppendingString:@"/tmp/"],
            @"DYLD_ROOT_PATH": root, @"SIMULATOR_ROOT": root, @"IPHONE_SIMULATOR_ROOT": root,
            @"DYLD_SHARED_CACHE_DIR": [root stringByAppendingString:@"/System/Library/Caches/com.apple.dyld"],
            @"DYLD_FALLBACK_FRAMEWORK_PATH": [root stringByAppendingString:@"/System/Library/Frameworks"],
            @"DYLD_FALLBACK_LIBRARY_PATH": [root stringByAppendingString:@"/usr/lib"],
            @"DYLD_INSERT_LIBRARIES": library,
            @"SIMULATOR_SHARED_RESOURCES_DIRECTORY": data, @"IPHONE_SHARED_RESOURCES_DIRECTORY": data,
            @"SIMULATOR_CAPABILITIES": capabilities,
            @"SIMULATOR_MAINSCREEN_WIDTH": width, @"SIMULATOR_MAINSCREEN_HEIGHT": height,
            @"SIMULATOR_MAINSCREEN_SCALE": [NSString stringWithFormat:@"%f", scale], @"SIMULATOR_MAINSCREEN_PITCH": [NSString stringWithFormat:@"%f", [display[@"main-screen-pitch"] doubleValue]],
            @"SIMULATOR_PRODUCT_CLASS": profile[@"productClass"] ?: @"", @"SIMULATOR_MODEL_IDENTIFIER": profile[@"modelIdentifier"] ?: @"",
            @"SIMULATOR_RUNTIME_VERSION": system[@"ProductVersion"] ?: @"", @"SIMULATOR_RUNTIME_BUILD_VERSION": system[@"ProductBuildVersion"] ?: @"",
            @"SIMULATOR_ARCHS": @"arm64", @"SIMULATOR_HOST_HOME": NSHomeDirectory(), @"SIMULATOR_DEVICE_NAME": device,
            @"SIMULATOR_UDID": @"00000000-0000-0000-0000-000000000000",
            @"COMPOSE_SWIFTUI_SIMULATOR_APP": program,
            @"COMPOSE_SWIFTUI_SIMULATOR_DEVICE": [NSString stringWithFormat:@"%.0f,%.0f,%g,%g,%g,%@,%@,%@,%.17g,%.17g,%.17g,%.17g,%.17g,%@,%@", points.width, points.height, scale, top, bottom, pad ? @"pad" : @"phone", style, device, [can[@"DeviceCornerRadius"] doubleValue], sensors.origin.x, sensors.origin.y, sensors.size.width, sensors.size.height, width, height],
        } mutableCopy];
        [environment addEntriesFromDictionary:profile[@"environment"] ?: @{}];
        [environment addEntriesFromDictionary:extra];

        children = [NSMutableArray new];
        gone = dispatch_semaphore_create(0); ready = dispatch_semaphore_create(0); saved = dispatch_semaphore_create(0);
        [NSApplication sharedApplication];
        for (NSNumber *n in @[@(SIGTERM), @(SIGINT), @(SIGHUP)]) {
            signal(n.intValue, SIG_IGN);
            dispatch_source_t s = dispatch_source_create(DISPATCH_SOURCE_TYPE_SIGNAL, n.intValue, 0, dispatch_get_global_queue(0, 0));
            dispatch_source_set_event_handler(s, ^{ quit(0); });
            dispatch_resume(s); CFBridgingRetain(s);
        }
        readAhead();
        serve();
        // Every app asks for these two at its start: they start with it.
        dispatch_async(broker, ^{ for (NSString *name in @[@"com.apple.cfprefsd.daemon", @"com.apple.MTLCompilerService"]) begin(programs()[name]); });
        if (port) { makeScreen(title); serveScreen(); }
        else if (!headless) openWindow(title, place);
        pid_t pid = launch(@[program]);
        if (!pid) return 1;
        running = pid;
        dispatch_async(dispatch_get_global_queue(0, 0), ^{
            int status = 0; waitpid(pid, &status, 0);
            dispatch_semaphore_signal(gone);
            if (WIFSIGNALED(status) && !quitting) fprintf(stderr, "The app crashed: %s\n", strsignal(WTERMSIG(status)));
            quit(WIFEXITED(status) ? WEXITSTATUS(status) : 1);
        });
        [NSThread detachNewThreadWithBlock:^{
            char *line = NULL; size_t n = 0; BOOL up = NO;
            while (getline(&line, &n, stdin) > 0) {
                NSString *command = [@(line) stringByTrimmingCharactersInSet:NSCharacterSet.newlineCharacterSet];
                // The others wait for the app; one that never comes up can still be left.
                if (!up && ![command isEqual:@"quit"]) dispatch_semaphore_wait(ready, DISPATCH_TIME_FOREVER), up = YES;
                run(command);
            }
        }];
    }
    [NSApp run];
    return 0;
}
