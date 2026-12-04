#import "../../desktop-tauri/src-tauri/native/macos_webkit_bridge.m"

// The test uses a temporary directory and an HTTP server on loopback.
int lindo_ech_verify_leaf_der(const uint8_t *bytes, size_t length, const char *host) { return 0; }

@interface ArchiveFixtureHost : LindoBrowseHost
@property NSURL *directory;
@property NSURL *saved;
@property NSString *failure;
@property NSUInteger presentations;
@end

@implementation ArchiveFixtureHost
- (NSURL *)downloadsDirectory { return _directory; }
- (void)revealFile:(NSURL *)url { _saved = url; }
- (void)reportError:(NSString *)title detail:(NSString *)detail {
    _failure = [NSString stringWithFormat:@"%@ %@", title, detail];
}
- (void)presentPage { _presentations++; [self.window orderBack:nil]; }
@end

static void require(BOOL value, NSString *message) {
    if (!value) { NSLog(@"%@", message); exit(1); }
}

static void waitFor(BOOL (^ready)(void), NSString *message) {
    NSDate *end = [NSDate dateWithTimeIntervalSinceNow:12];
    while (!ready() && end.timeIntervalSinceNow > 0) {
        [NSRunLoop.currentRunLoop runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]];
    }
    require(ready(), message);
}

int main(int argc, const char **argv) {
    @autoreleasepool {
        require(argc == 3, @"Expected loopback origin and temporary Downloads directory");
        [NSApplication sharedApplication];
        NSURL *origin = [NSURL URLWithString:@(argv[1])];
        require([origin.host isEqual:@"127.0.0.1"], @"Expected a local fixture");
        ArchiveFixtureHost *host = [[ArchiveFixtureHost alloc] initWithDataStore:WKWebsiteDataStore.nonPersistentDataStore];
        host.directory = [NSURL fileURLWithPath:@(argv[2]) isDirectory:YES];

        void (^open)(NSString *) = ^(NSString *path) {
            [host openUrl:[origin URLByAppendingPathComponent:path] dark:NO];
        };
        open(@"connect");
        waitFor(^BOOL{ return host.presentations == 1 && [host.web.title isEqual:@"Connect fixture"]; }, @"Connect did not load");
        [host.window close];
        open(@"archive");
        waitFor(^BOOL{ return host.saved || host.failure; }, @"No download result");
        require(!host.failure, host.failure);
        require([host.saved.lastPathComponent isEqual:@"user_archive-fixture (1).zip"], @"Unexpected download name");
        require(host.presentations == 1 && !host.window.isVisible, @"Download presented the previous Connect page");

        host.saved = nil;
        open(@"interrupted");
        waitFor(^BOOL{ return host.failure != nil; }, @"Missing error for interrupted download");
        require(!host.saved && host.downloads.count == 0, @"Incomplete archive was kept");
        host.failure = nil;
        open(@"expired");
        waitFor(^BOOL{ return host.failure != nil; }, @"Missing download error");
        require([host.failure containsString:@"410"], host.failure);
        require(host.presentations == 1, @"Expired attachment showed the previous page");

        host.failure = nil;
        open(@"login");
        waitFor(^BOOL{ return [host.web.title isEqual:@"Sign in"] && host.presentations == 2; }, @"Login page did not open");
        require(!host.failure, host.failure);
        [host.window close];
        open(@"slow");
        waitFor(^BOOL{ return host.downloads.count == 1; }, @"Download did not begin");
        NSURL *stagingDir = [[host.downloads.objectEnumerator nextObject] URLByDeletingLastPathComponent];
        [host invalidate];
        waitFor(^BOOL{ return ![NSFileManager.defaultManager fileExistsAtPath:stagingDir.path]; }, @"Account switch left a partial file");
        require(!host.saved && !host.failure && !host.window.isVisible, @"Cancelled download affected the new account");
    }
    return 0;
}
