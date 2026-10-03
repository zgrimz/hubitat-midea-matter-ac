import org.codehaus.groovy.control.CompilerConfiguration

// Execute the actual driver with a controllable clock and Hubitat boundary
// stubs. No source extraction or duplicated recovery implementation.
abstract class DriverHarness extends Script {
    long clockMillis = 1000000L
    Map<String, Map> jobs = [:]
    List<String> sent = []
    List<Map> events = []
    boolean failNextSend = false

    void metadata(Closure ignored) {}
    long now() { clockMillis }
    void setClock(long value) { clockMillis = value }
    void failOneSend() { failNextSend = true }
    void runIn(Number seconds, String handler, Map options = [:]) {
        assert options.overwrite == true
        jobs[handler] = [at: clockMillis + seconds.longValue() * 1000L]
    }
    void unschedule(String handler) { jobs.remove(handler) }
    void sendEvent(Map event) { events << event }
    void sendHubCommand(Object action) {
        sent << action.command
        if (failNextSend) {
            failNextSend = false
            throw new IllegalStateException('simulated send failure')
        }
    }
    Object getChildDevice(String ignored) { null }
    String getDataValue(String key) { binding.getVariable('device').data[key] }
    void fire(String handler) {
        Map job = jobs.remove(handler)
        assert job != null: "No scheduled ${handler}"
        clockMillis = job.at as Long
        invokeMethod(handler, null)
    }
}

class FakeDevice {
    String displayName = 'Test AC'
    String endpointId = '01'
    String id = '123'
    Map data = [:]
    Map settings
    void updateSetting(String key, Map setting) {
        settings[key] = setting.type == 'bool' ? setting.value.toBoolean() : setting.value
    }
    void updateDataValue(String key, String value) { data[key] = value }
    void deleteCurrentState(String ignored) {}
    Object currentValue(String ignored) { null }
}

class FakeMatter {
    List<List<Map>> reads = []
    List<List<Map>> subscriptions = []
    Map attributePath(Integer ep, Integer cluster, Integer attr) {
        [ep: ep, cluster: cluster, attr: attr]
    }
    String cleanSubscribe(Integer min, Integer max, List<Map> paths) {
        subscriptions << paths
        'subscribe'
    }
    String readAttributes(List<Map> paths) {
        reads << paths
        'read'
    }
}

class FakeLog {
    void debug(Object ignored) {}
    void info(Object ignored) {}
    void warn(Object ignored) {}
    void error(Object ignored) {}
}

def loader = new GroovyClassLoader(this.class.classLoader)
loader.parseClass('''package hubitat.device
class HubAction {
    String command
    HubAction(String command, Object protocol) { this.command = command }
}''')
loader.parseClass('package hubitat.device; enum Protocol { MATTER }')
loader.parseClass('package hubitat.matter; enum DataType { INT16, UINT8 }')
def config = new CompilerConfiguration(scriptBaseClass: DriverHarness.name)
File source = new File('Midea_Matter_AC.groovy')
assert source.isFile(): 'Run from the repository root'
Class driverClass = new GroovyShell(loader, new Binding(), config).parse(source).class

def makeDriver = { Map overrides = [:], Map savedState = [:] ->
    Map settings = [logEnable: false, txtEnable: false, refreshInterval: '30',
                    reverseSetpointBytes: false, setpointStep: '0.5',
                    probeRunningState: false, createThermostatChild: false,
                    createModeSwitches: false] + overrides
    Map variables = [state: savedState, settings: settings,
                     device: new FakeDevice(settings: settings),
                     matter: new FakeMatter(), log: new FakeLog(),
                     location: [temperatureScale: 'C', timeZone: TimeZone.getTimeZone('UTC')]]
    variables.putAll(settings)
    DriverHarness driver = driverClass.newInstance() as DriverHarness
    driver.binding = new Binding(variables)
    driver.run()
    driver
}

def driver = makeDriver()
driver.initialize()
assert driver.sent == ['subscribe', 'read']
assert driver.jobs.keySet() == ['scheduledRefresh', 'checkNetworkStatus'] as Set
assert driver.state.lastMatterInitializeAt == 1000000L

// A hundred errors across a minute produce no extra immediate requests and
// only one trailing recovery. The deadline never slides with each error.
100.times { int index ->
    driver.setClock(1000000L + (index * 590L))
    driver.initialize()
    assert driver.jobs.retryMatterInitialization.at <= 1061000L
    assert driver.state.matterInitializeDeferredUntil == 1060000L
}
assert driver.sent.size() == 2
assert driver.jobs.keySet() == ['scheduledRefresh', 'checkNetworkStatus', 'retryMatterInitialization'] as Set
driver.fire('retryMatterInitialization')
assert driver.sent == ['subscribe', 'read', 'subscribe', 'read']
assert !driver.jobs.containsKey('retryMatterInitialization')
assert !driver.state.containsKey('matterInitializeDeferredUntil')
assert driver.state.lastMatterInitializeAt >= 1060000L
assert driver.state.lastMatterInitializeAt < 1061000L

// A failed transport send still starts the cooldown before callbacks return.
driver = makeDriver()
driver.failOneSend()
driver.initialize()
driver.initialize()
assert driver.sent.size() == 2
assert driver.jobs.containsKey('retryMatterInitialization')

// Reboot can restore schedules from persisted state while recovery waits.
driver = makeDriver([:], [lastMatterInitializeAt: 995000L])
driver.initialize()
assert driver.sent.empty
assert driver.jobs.scheduledRefresh.at == 2800000L
assert driver.jobs.checkNetworkStatus.at == 1300000L
assert driver.jobs.retryMatterInitialization.at == 1055000L
driver.fire('retryMatterInitialization')
assert driver.sent == ['subscribe', 'read']

// Save Preferences applies a new interval immediately despite the cooldown,
// cancels a pending recovery, and does not re-arm optional discovery.
driver = makeDriver([probeRunningState: true], [nativeDiscoveryDone: true])
driver.initialize()
driver.initialize()
driver.binding.setVariable('refreshInterval', '5')
driver.settings.refreshInterval = '5'
driver.updated()
assert driver.sent.size() == 4
assert driver.jobs.scheduledRefresh.at == driver.now() + 300000L
assert !driver.jobs.containsKey('retryMatterInitialization')
assert driver.state.nativeDiscoveryDone == true
assert driver.matter.reads.every { it.size() == 14 }
driver.retryMatterInitialization()
assert driver.sent.size() == 4
assert !driver.jobs.containsKey('retryMatterInitialization')

// Configure must bypass the cooldown and deliberately repeat discovery once.
driver.initialize()
assert driver.jobs.containsKey('retryMatterInitialization')
driver.configure()
assert driver.sent.size() == 6
assert !driver.jobs.containsKey('retryMatterInitialization')
assert driver.matter.reads.last().size() == 17
assert driver.state.nativeDiscoveryDone == true
driver.setClock(driver.now() + 61000L)
driver.retryMatterInitialization()
assert driver.sent.size() == 6
driver.initialize()
driver.initialize()
driver.fire('retryMatterInitialization')
assert driver.matter.reads.last().size() == 14
assert driver.state.nativeDiscoveryDone == true

// First-time probing stays one-shot even through a burst of error callbacks.
driver = makeDriver([probeRunningState: true])
driver.initialize()
assert driver.matter.reads.last().size() == 17
20.times { driver.initialize() }
driver.fire('retryMatterInitialization')
assert driver.matter.reads*.size() == [17, 14]

// Disabled polling survives setup; its absence does not disable recovery or
// the independent network-status job. Wall-clock rollback cannot stall it.
driver = makeDriver([refreshInterval: '0'], [lastMatterInitializeAt: 999000L])
driver.initialize()
assert !driver.jobs.containsKey('scheduledRefresh')
assert driver.jobs.containsKey('checkNetworkStatus')
driver.setClock(998000L)
driver.initialize()
assert driver.sent == ['subscribe', 'read']
assert !driver.jobs.containsKey('retryMatterInitialization')

println 'PASS: Matter initialization coalescing, lifecycle, failures, and discovery'
