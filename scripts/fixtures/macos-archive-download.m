#import "../../desktop-tauri/src-tauri/native/macos_webkit_bridge.m"

// The test uses a temporary directory and an HTTP server on loopback.
int lindo_ech_verify_leaf_der(const uint8_t *bytes, size_t length, const char *host) { return 0; }

@interface ArchiveFixtureHost : LindoBrowseHost
@property NSSavePanel *presentedPanel;
@property (copy) void (^choose)(NSURL *);
@property BOOL useNativePanel;
@property NSURL *saved;
@property NSString *failure;
@property NSUInteger presentations;
@end

@implementation ArchiveFixtureHost
- (void)presentSavePanel:(NSSavePanel *)panel completion:(void (^)(NSURL *))completion {
    _presentedPanel = panel;
    if (_useNativePanel) {
        [super presentSavePanel:panel completion:completion];
    } else {
        _choose = completion;
    }
}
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
        NSURL *folder = [NSURL fileURLWithPath:@(argv[2]) isDirectory:YES];
        NSURL *renamed = [folder URLByAppendingPathComponent:@"my archive.zip"];
        NSURL *existing = [folder URLByAppendingPathComponent:@"replace.zip"];
        NSData *original = [@"existing file" dataUsingEncoding:NSUTF8StringEncoding];
        void (^selectFile)(NSURL *, NSString *) = ^(NSURL *file, NSString *expectedName) {
            waitFor(^BOOL{ return host.choose != nil; }, @"No save dialog requested");
            require([host.presentedPanel.nameFieldStringValue isEqual:expectedName], @"Incorrect suggested name");
            void (^choose)(NSURL *) = host.choose;
            host.choose = nil;
            choose(file);
        };

        void (^open)(NSString *) = ^(NSString *path) {
            [host openUrl:[origin URLByAppendingPathComponent:path] dark:NO];
        };
        open(@"connect");
        waitFor(^BOOL{ return host.presentations == 1 && [host.web.title isEqual:@"Connect fixture"]; }, @"Connect did not load");
        [host.window close];
        open(@"archive");
        selectFile(renamed, @"user_archive-fixture.zip");
        waitFor(^BOOL{ return host.saved || host.failure; }, @"No download result");
        require(!host.failure, host.failure);
        require([host.saved isEqual:renamed], @"Did not save at selected path");
        require(host.presentations == 1 && !host.window.isVisible, @"Download presented the previous Connect page");

        host.saved = nil;
        host.useNativePanel = YES;
        host.presentedPanel = nil;
        open(@"archive");
        waitFor(^BOOL{ return host.presentedPanel.isVisible; }, @"Native Save panel did not open");
        require(!host.window.isVisible, @"Save panel reopened Connect");
        [host.presentedPanel cancel:nil];
        waitFor(^BOOL{ return host.downloads.count == 0; }, @"Cancelled dialog still has a download");
        require(!host.saved && !host.failure, @"Cancel was treated as a download or an error");
        host.useNativePanel = NO;

        open(@"interrupted");
        selectFile(existing, @"partial.zip");
        waitFor(^BOOL{ return host.failure != nil; }, @"Missing error for interrupted download");
        require(!host.saved && host.downloads.count == 0, @"Incomplete archive was kept");
        require([[NSData dataWithContentsOfURL:existing] isEqual:original], @"Interrupted transfer overwrote existing file");
        host.failure = nil;
        open(@"archive");
        selectFile(existing, @"user_archive-fixture.zip");
        waitFor(^BOOL{ return host.saved || host.failure; }, @"No replacement result");
        require([host.saved isEqual:existing] && !host.failure, @"Confirmed replacement did not save");
        host.saved = nil;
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
        selectFile(renamed, @"partial.zip");
        NSURL *stagingDir = host.downloads.objectEnumerator.nextObject.stagedFile.URLByDeletingLastPathComponent;
        require(stagingDir != nil, @"Missing staged download");
        [host invalidate];
        waitFor(^BOOL{ return ![NSFileManager.defaultManager fileExistsAtPath:stagingDir.path]; }, @"Account switch left a partial file");
        require(!host.saved && !host.failure && !host.window.isVisible, @"Cancelled download affected the new account");

        ArchiveFixtureHost *pending = [[ArchiveFixtureHost alloc] initWithDataStore:WKWebsiteDataStore.nonPersistentDataStore];
        pending.useNativePanel = YES;
        [pending openUrl:[origin URLByAppendingPathComponent:@"slow"] dark:NO];
        waitFor(^BOOL{ return pending.presentedPanel.isVisible; }, @"No save panel before account switch");
        [pending invalidate];
        waitFor(^BOOL{ return !pending.presentedPanel.isVisible && pending.downloads.count == 0; }, @"Old account's save panel stayed open");
        require(!pending.saved && !pending.failure, @"Cancelled save panel affected the new account");
    }
    return 0;
}
