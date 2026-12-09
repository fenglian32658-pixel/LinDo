#import <Cocoa/Cocoa.h>

@interface LindoBridgeHost : NSObject
- (void)show:(BOOL)dark loginMode:(BOOL)loginMode;
- (void)hide;
@end

// This test opens local windows without navigating or trusting any certificate.
int lindo_ech_verify_leaf_der(const uint8_t *bytes, size_t len, const char *host) { return 0; }

static BOOL runSheet(NSWindow *window, LindoBridgeHost *host, BOOL login) {
    NSAppearance *light = [NSAppearance appearanceNamed:NSAppearanceNameAqua];
    NSAppearance *dark = [NSAppearance appearanceNamed:NSAppearanceNameDarkAqua];
    NSApp.appearance = light;
    NSAppearance *original = window.appearance;
    [window makeKeyAndOrderFront:nil];
    [host show:NO loginMode:login];
    BOOL attached = window.attachedSheet != nil;
    [host hide];
    NSApp.appearance = dark;
    NSAppearanceName expected = original ? original.name : dark.name;
    NSAppearanceName active = [window.effectiveAppearance bestMatchFromAppearancesWithNames:
                               @[NSAppearanceNameAqua, NSAppearanceNameDarkAqua]];
    return attached && window.appearance == original && [active isEqualToString:expected];
}

int main(void) {
    @autoreleasepool {
        [NSApplication sharedApplication];
        [NSApp setActivationPolicy:NSApplicationActivationPolicyAccessory];
        [NSApp finishLaunching];
        NSWindow *window = [[NSWindow alloc] initWithContentRect:NSMakeRect(-2000, -2000, 120, 90)
                                                       styleMask:NSWindowStyleMaskTitled
                                                         backing:NSBackingStoreBuffered defer:NO];
        LindoBridgeHost *host = [LindoBridgeHost new];
        if (!runSheet(window, host, NO)) {
            NSLog(@"Verification sheet broke system appearance inheritance");
            return 1;
        }
        window.appearance = [NSAppearance appearanceNamed:NSAppearanceNameDarkAqua];
        if (!runSheet(window, host, YES)) {
            NSLog(@"Login sheet replaced the user's explicit appearance");
            return 1;
        }
    }
    return 0;
}
