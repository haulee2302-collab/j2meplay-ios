import 'dart:async';
import 'dart:typed_data';

import '../../lib/jvm/classfile.dart';
import '../../lib/jvm/jar.dart';
import '../../lib/jvm/vm.dart';

void check(bool condition, String message) {
  if (!condition) throw StateError(message);
}

Future<void> until(bool Function() ready) async {
  final clock = Stopwatch()..start();
  while (!ready()) {
    if (clock.elapsedMilliseconds > 2000) {
      throw StateError('Scheduler did not wake');
    }
    await Future<void>.delayed(const Duration(milliseconds: 5));
  }
}

Future<void> main() async {
  final vm = createVm();
  vm.mainThread = vm.uiThread;
  final cls = JClass('SchedulerTest');
  final info = MethodInfo(0, 'run', '()V')
    ..maxLocals = 1
    ..code = Uint8List.fromList([177]); // return
  final method = JMethod(cls, 'run', '()V', info, null);
  cls.methods[method.key] = method;

  final alarms = <Duration>[];
  final scheduler = runZoned(
    vm.runScheduler,
    zoneSpecification: ZoneSpecification(
      createTimer: (self, parent, zone, duration, callback) {
        alarms.add(duration);
        return parent.createTimer(zone, duration, callback);
      },
    ),
  );
  try {
    await Future<void>.delayed(const Duration(milliseconds: 30));
    check(alarms.isEmpty, 'Empty scheduler still polls');

    final first = vm.newThread(method, []);
    await until(() => first.done);

    // Use the actual Thread.sleep native entry point.
    final sleeper = vm.newThread(method, []);
    final sleep = vm.findMethod(vm.loadClass('java/lang/Thread'), 'sleep(J)V')!;
    sleep.native!(vm, sleeper, [30000, null]);
    await until(() => alarms.any((d) => d.inSeconds >= 20));
    check(!sleeper.done, 'Sleeping thread ran early');

    final second = vm.newThread(method, []);
    await until(() => second.done);
    check(!sleeper.done, 'New thread woke a sleeping Java thread early');

    var ready = false;
    final blocked = vm.newThread(method, []);
    blocked.blocker = () => ready;
    await Future<void>.delayed(const Duration(milliseconds: 30));
    check(!blocked.done, 'Generic blocker ignored');
    ready = true;
    await until(() => blocked.done);

    var inputReady = false;
    final io = vm.newThread(method, []);
    vm.block(io, () => inputReady, () => null, slots: 0, eventDriven: true);
    final beforeIo = alarms.where((alarm) => alarm.inMilliseconds == 8).length;
    await Future<void>.delayed(const Duration(milliseconds: 30));
    check(!io.done, 'I/O blocker ignored');
    check(alarms.where((alarm) => alarm.inMilliseconds == 8).length == beforeIo,
        'Event-driven I/O still polls');
    inputReady = true;
    vm.signalIo();
    await until(() => io.done);

    final shortSleep = vm.newThread(method, []);
    final deadline = vm.clock.elapsedMilliseconds + 40;
    sleep.native!(vm, shortSleep, [40, null]);
    await until(() => shortSleep.done);
    check(vm.clock.elapsedMilliseconds >= deadline, 'Sleep ended too soon');

    final task = JObject(cls);
    final previous = vm.currentThread;
    vm.addTimer(VmTimer(task, vm.clock.elapsedMilliseconds + 40, 0));
    await until(() => vm.currentThread != previous && vm.currentThread!.done);
    check(vm.timers.isEmpty, 'One-shot timer retained');

    final cancelled = VmTimer(task, vm.clock.elapsedMilliseconds + 30000, 0);
    vm.addTimer(cancelled);
    vm.cancelTimer(cancelled);
    await until(() => vm.timers.isEmpty);
    check(!sleeper.done, 'Sleeping thread ended early');
  } finally {
    vm.stop();
    await scheduler.timeout(const Duration(seconds: 2));
  }
  print('Scheduler idle, sleep, wake, timer, blocker and stop passed');
}
