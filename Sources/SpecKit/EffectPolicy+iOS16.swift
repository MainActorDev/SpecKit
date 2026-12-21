import Foundation

@available(iOS 16.0, macOS 13.0, *)
public extension EffectPolicy {
    /// Duration-based debounce convenience for modern call sites.
    static func debounce(_ key: EffectKey, for duration: Duration) -> EffectPolicy {
        .debounce(key, duration.specKitTimeInterval)
    }
}

@available(iOS 16.0, macOS 13.0, *)
private extension Duration {
    /// Converts `Duration` into seconds as `TimeInterval`.
    var specKitTimeInterval: TimeInterval {
        let components = self.components
        return TimeInterval(components.seconds) + (TimeInterval(components.attoseconds) / 1_000_000_000_000_000_000)
    }
}
