#import "../../desktop-tauri/src-tauri/native/macos_webkit_bridge.m"

// The test only navigates to its loopback HTTP fixture.
int lindo_ech_verify_leaf_der(const uint8_t *bytes, size_t length, const char *host) { return 0; }

static void require(BOOL ok, NSString *message) {
    if (!ok) { NSLog(@"%@", message); exit(1); }
}

static void waitFor(BOOL (^ready)(void)) {
    NSDate *end = [NSDate dateWithTimeIntervalSinceNow:15];
    while (!ready() && end.timeIntervalSinceNow > 0) {
        [NSRunLoop.currentRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]];
    }
    require(ready(), @"WebKit timed out");
}

static id evaluate(WKWebView *view, NSString *js, NSDictionary *args) {
    __block BOOL done = NO;
    __block id result;
    [view callAsyncJavaScript:js arguments:args inFrame:nil inContentWorld:WKContentWorld.defaultClientWorld
        completionHandler:^(id value, NSError *error) {
            require(!error, error.localizedDescription);
            result = value;
            done = YES;
        }];
    waitFor(^BOOL{ return done; });
    return result;
}

int main(int argc, const char **argv) {
    @autoreleasepool {
        require(argc == 3, @"Expected loopback URL and request script");
        [NSApplication sharedApplication];
        LindoBridgeHost *host = [LindoBridgeHost new];
        WKWebViewConfiguration *config = [WKWebViewConfiguration new];
        config.websiteDataStore = WKWebsiteDataStore.nonPersistentDataStore;
        host.web = [[WKWebView alloc] initWithFrame:NSMakeRect(0,0,800,600) configuration:config];
        NSString *origin = @(argv[1]);
        require([origin hasPrefix:@"http://127.0.0.1:"], @"Expected loopback URL");
        [host.web loadRequest:[NSURLRequest requestWithURL:[NSURL URLWithString:origin]]];
        waitFor(^BOOL{ return !host.web.loading && host.web.URL != nil; });
        NSString *post = [NSString stringWithContentsOfFile:@(argv[2]) encoding:NSUTF8StringEncoding error:nil];
        NSDictionary *(^send)(NSString *) = ^NSDictionary *(NSString *raw) {
            return evaluate(host.web, post, @{@"raw":raw});
        };
        require([send(@"draft")[@"status"] integerValue] == 403, @"Expected a rejected draft");
        host.showingForumConnection = YES;
        [host show:NO loginMode:YES];
        require(host.panel.isVisible && host.web.window == host.panel, @"Site panel did not attach to its WebView");
        evaluate(host.web, @"document.getElementById('finish').click(); return true", @{});
        waitFor(^BOOL{ return !host.web.loading && [host.web.URL.path isEqualToString:@"/confirmed"]; });
        evaluate(host.web, @"sessionStorage.fixture = 'same tab'; return true", @{});
        [host hide];
        require(!host.panel.isVisible && host.web.window == nil, @"Site panel still visible");
        require([evaluate(host.web, @"return sessionStorage.fixture", @{}) isEqual:@"same tab"], @"Tab changed");
        require([send(@"draft")[@"status"] integerValue] == 200, @"Manual resend failed");
        require([send(@"next")[@"status"] integerValue] == 200, @"Next reply failed");
    }
    return 0;
}
