# Bind the lifetime of AVFoundation players to their owning VM.
function(j2meplay_audio_source source)
  set(audio "${${source}}")
  string(REPLACE "setCategory:AVAudioSessionCategoryPlayback error:"
    "setCategory:AVAudioSessionCategoryPlayback withOptions:AVAudioSessionCategoryOptionMixWithOthers error:"
    audio "${audio}")
  string(REPLACE "    static BOOL initialized = NO;\n    if (!initialized) {"
    "    static dispatch_once_t once;\n    dispatch_once(&once, ^{" audio "${audio}")
  string(REPLACE "        initialized = YES;\n    }" "    });" audio "${audio}")
  string(REPLACE "    static NSURL *url = nil;\n    if (!url) {"
    "    static NSURL *url = nil;\n    static dispatch_once_t once;\n    dispatch_once(&once, ^{" audio "${audio}")
  string(REPLACE "    }\n    return url;" "    });\n    return url;" audio "${audio}")
  string(FIND "${audio}" "// Event type for END_OF_MEDIA" first)
  string(FIND "${audio}" "// WAV/MP3 — AVAudioPlayer" last)
  if(first LESS 0 OR last LESS_EQUAL first)
    message(FATAL_ERROR "Unsupported JarBox audio lifecycle")
  endif()
  string(SUBSTRING "${audio}" 0 ${first} before)
  string(SUBSTRING "${audio}" ${last} -1 after)
  set(owners [=[
static NSMutableDictionary<NSValue *, NSMutableSet *> *audioOwners;
static NSMutableDictionary<NSValue *, NSMutableSet *> *midiOwners;

static void track_player(id player, JpPlayScreen *screen, BOOL midi) {
    NSValue *key = [NSValue valueWithPointer:screen];
    @synchronized([AVAudioSession class]) {
        if (!audioOwners) audioOwners = [NSMutableDictionary new];
        if (!midiOwners) midiOwners = [NSMutableDictionary new];
        NSMutableDictionary *owners = midi ? midiOwners : audioOwners;
        NSMutableSet *players = owners[key];
        if (!players) {
            players = [NSMutableSet new];
            owners[key] = players;
        }
        [players addObject:player];
    }
}

static void untrack_player(id player, JpPlayScreen *screen, BOOL midi) {
    NSValue *key = [NSValue valueWithPointer:screen];
    @synchronized([AVAudioSession class]) {
        NSMutableDictionary *owners = midi ? midiOwners : audioOwners;
        [owners[key] removeObject:player];
        if ([owners[key] count] == 0) [owners removeObjectForKey:key];
    }
}

void jp_ios_audio_stop(JpPlayScreen *screen) {
    NSValue *key = [NSValue valueWithPointer:screen];
    NSSet *audioPlayers, *midiPlayers;
    @synchronized([AVAudioSession class]) {
        audioPlayers = audioOwners[key];
        midiPlayers = midiOwners[key];
        [audioOwners removeObjectForKey:key];
        [midiOwners removeObjectForKey:key];
    }
    for (AVAudioPlayer *player in audioPlayers) {
        [player stop];
        CFRelease((__bridge CFTypeRef)player);
    }
    if (midiPlayers.count > 0) {
        void (^stopMidi)(void) = ^{
            for (AVMIDIPlayer *player in midiPlayers) {
                [player stop];
                CFRelease((__bridge CFTypeRef)player);
            }
        };
        if ([NSThread isMainThread]) stopMidi();
        else dispatch_sync(dispatch_get_main_queue(), stopMidi);
    }
}

]=])
  set(audio "${before}${owners}${after}")
  string(REPLACE "    player.delegate = getAudioDelegate();\n" "" audio "${audio}")
  foreach(entry "untrack_audio_player;untrack_player;NO" "track_audio_player;track_player;NO"
      "untrack_midi_player;untrack_player;YES" "track_midi_player;track_player;YES")
    list(GET entry 0 old_method)
    list(GET entry 1 new_method)
    list(GET entry 2 is_midi)
    string(REPLACE "${old_method}(player);"
      "${new_method}(player, jp_play_screen_for_vm(runtime->jvm), ${is_midi});" audio "${audio}")
  endforeach()
  foreach(method audioStart audioMidiStart audioPlayTone)
    set(signature "static s32 n_${method}(Runtime *runtime, JClass *clazz) {")
    string(REPLACE "${signature}"
      "${signature}\n    if (!jp_play_screen_audio_enabled(runtime->jvm)) return RUNTIME_STATUS_NORMAL;"
      audio "${audio}")
  endforeach()
  set(${source} "#include \"PlayScreen.h\"\n${audio}" PARENT_SCOPE)
endfunction()
