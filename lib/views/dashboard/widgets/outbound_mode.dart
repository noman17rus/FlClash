import 'dart:async';

import 'package:collection/collection.dart';
import 'package:fl_clash/common/common.dart';
import 'package:fl_clash/common/service_probe.dart';
import 'package:fl_clash/enum/enum.dart';
import 'package:fl_clash/models/models.dart';
import 'package:fl_clash/providers/ip_quality.dart';
import 'package:fl_clash/providers/outbound_ip.dart';
import 'package:fl_clash/providers/providers.dart';
import 'package:fl_clash/providers/routed_probe.dart';
import 'package:fl_clash/plugins/service.dart';
import 'package:fl_clash/ui/icons/icons.dart';
import 'package:fl_clash/ui/ui.dart';
import 'package:fl_clash/views/dashboard/layout.dart';
import 'package:fl_clash/views/dashboard/style.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import 'package:flutter/widgets.dart';

import 'card.dart';
import 'bye_dpi_toggle.dart';
import 'wdtt_status.dart';

Glyph _glyphOf(Mode mode) => switch (mode) {
  Mode.rule => AppGlyphs.rules,
  Mode.global => AppGlyphs.proxies,
  Mode.direct => AppGlyphs.target,
};

void _changeMode(WidgetRef ref, Mode mode) {
  if (ref.read(patchClashConfigProvider).mode == mode) return;
  ref.read(setupActionProvider.notifier).changeMode(mode);
}

class OutboundModeCard extends ConsumerWidget {
  const OutboundModeCard({super.key});

  static const _outer = 26.0;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final wdttProfile = _wdttProfileId(ref);
    if (wdttProfile != null) {
      return WdttRouteCard(key: ValueKey(wdttProfile), profileId: wdttProfile);
    }
    final mode = ref.watch(
      patchClashConfigProvider.select((state) => state.mode),
    );
    final tone = DashboardColors.of(context).tone;
    final style = AppTextStyle.footnote.of(context, emphasized: true);
    return DashboardCard(
      semanticLabel: context.appLocalizations.outboundMode,
      child: Column(
        children: [
          DashboardCardHeader(
            glyph: AppGlyphs.split,
            title: context.appLocalizations.outboundMode,
          ),
          const SizedBox(height: 12),
          DashboardConnectedGroup(
            children: [
              for (final (index, item) in Mode.values.indexed)
                Expanded(
                  child: DashboardConnectedButton(
                    selected: item == mode,
                    first: index == 0,
                    last: index == Mode.values.length - 1,
                    outer: _outer,
                    inner: 12,
                    background: tone,
                    semanticLabel: item.label,
                    onTap: () => _changeMode(ref, item),
                    builder: (foreground) => SizedBox(
                      height: 52,
                      child: Column(
                        mainAxisAlignment: MainAxisAlignment.center,
                        spacing: 2,
                        children: [
                          GlyphIcon(
                            _glyphOf(item),
                            size: 18,
                            color: foreground,
                          ),
                          Text(
                            item.label,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: style.copyWith(color: foreground),
                          ),
                        ],
                      ),
                    ),
                  ),
                ),
            ],
          ),
        ],
      ),
    );
  }
}

/// The desktop control row's mode switch; its buttons sit as far in from the
/// card's ends as from its edges so their corners stay concentric.
class OutboundModeBar extends ConsumerWidget {
  const OutboundModeBar({super.key});

  static const _inset = 8.0;

  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final wdttProfile = _wdttProfileId(ref);
    if (wdttProfile != null) {
      return WdttRouteCard(
        key: ValueKey(wdttProfile),
        profileId: wdttProfile,
        compact: true,
      );
    }
    final density = DashboardDensityScope.of(context);
    final mode = ref.watch(
      patchClashConfigProvider.select((state) => state.mode),
    );
    final appLocalizations = context.appLocalizations;
    final outer = dashboardCardRadius(density) - _inset;
    final style = AppTextStyle.subheadline.of(context, emphasized: true);
    return DashboardCard(
      semanticLabel: appLocalizations.outboundMode,
      padding: EdgeInsetsDirectional.fromSTEB(
        dashboardCardPadding(density).left,
        _inset,
        _inset,
        _inset,
      ),
      child: LayoutBuilder(
        builder: (context, constraints) => Row(
          spacing: 16,
          children: [
            GlyphIcon(
              AppGlyphs.split,
              size: 18,
              color: context.colorScheme.onSurfaceVariant,
            ),
            ConstrainedBox(
              constraints: BoxConstraints(maxWidth: constraints.maxWidth / 4),
              child: Text(
                appLocalizations.outboundMode,
                maxLines: 1,
                overflow: TextOverflow.ellipsis,
                style: DashboardText.cardTitle(context),
              ),
            ),
            Expanded(
              child: DashboardConnectedGroup(
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  for (final (index, item) in Mode.values.indexed)
                    Expanded(
                      child: DashboardConnectedButton(
                        selected: item == mode,
                        first: index == 0,
                        last: index == Mode.values.length - 1,
                        outer: outer,
                        inner: 10,
                        background: DashboardColors.of(context).tone,
                        semanticLabel: item.label,
                        onTap: () => _changeMode(ref, item),
                        builder: (foreground) => Row(
                          mainAxisAlignment: MainAxisAlignment.center,
                          spacing: 6,
                          children: [
                            GlyphIcon(
                              _glyphOf(item),
                              size: 18,
                              color: foreground,
                            ),
                            Flexible(
                              child: Text(
                                item.label,
                                maxLines: 1,
                                overflow: TextOverflow.ellipsis,
                                style: style.copyWith(color: foreground),
                              ),
                            ),
                          ],
                        ),
                      ),
                    ),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }
}

int? _wdttProfileId(WidgetRef ref) => system.isAndroid
    ? ref.watch(
        currentProfileProvider.select((profile) {
          return profile?.overrides.wdttFallbackLink.isWdttLink == true
              ? profile?.id
              : null;
        }),
      )
    : null;

class WdttRouteCard extends ConsumerStatefulWidget {
  const WdttRouteCard({
    super.key,
    required this.profileId,
    this.compact = false,
    this.simple = false,
  });

  final int profileId;
  final bool compact;
  final bool simple;

  @override
  ConsumerState<WdttRouteCard> createState() => _WdttRouteCardState();
}

class _WdttRouteCardState extends ConsumerState<WdttRouteCard> {
  static final _vlessExit = RegExp(r'^"(?:[^"\\]|\\.)*" Vless ');
  late final OutboundIpProbe _probe;
  Timer? _refresh;
  Timer? _statusRefresh;
  Timer? _warpRefresh;
  Map<Object?, Object?>? _failoverStatus;
  bool _loadingStatus = false;
  bool _warpChecking = false;
  bool _warpCheckScheduled = false;
  bool? _warpWorking;
  DateTime? _warpCheckedAt;
  bool _autoWdtt = false;
  bool _autoWdttLoaded = false;

  String get _warpGroup => warpRouteGroupName(widget.profileId);

  Future<void> _checkWarp() async {
    if (_warpChecking || !mounted) return;
    final selected = ref.read(currentProfileProvider)?.selectedMap[_warpGroup];
    if (selected != _warpGroup ||
        !ref.read(isStartProvider) ||
        ref.read(suspendProvider) ||
        !ref.read(appVisibleProvider)) {
      if (_warpWorking != null) setState(() => _warpWorking = null);
      return;
    }
    setState(() => _warpChecking = true);
    try {
      final response = await request.getTextResponseForUrl(
        'https://www.cloudflare.com/cdn-cgi/trace',
        timeout: const Duration(seconds: 5),
      );
      final working = RegExp(
        r'^warp=(?:on|plus)\s*$',
        multiLine: true,
      ).hasMatch(response.data ?? '');
      if (!mounted) return;
      setState(() {
        _warpWorking = working;
        _warpChecking = false;
        _warpCheckedAt = DateTime.now();
      });
    } catch (_) {
      if (!mounted) return;
      setState(() {
        _warpWorking = false;
        _warpChecking = false;
        _warpCheckedAt = DateTime.now();
      });
    }
  }

  void _scheduleWarpCheck() {
    if (_warpCheckScheduled || _warpChecking) return;
    _warpCheckScheduled = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _warpCheckScheduled = false;
      _checkWarp();
    });
  }

  void _checkWarpIfSelected() {
    if (!mounted || !ref.read(appVisibleProvider)) return;
    final selected = ref.read(currentProfileProvider)?.selectedMap[_warpGroup];
    if (selected == _warpGroup &&
        ref.read(isStartProvider) &&
        !ref.read(suspendProvider)) {
      _checkWarp();
    } else if (_warpWorking != null) {
      setState(() => _warpWorking = null);
    }
  }

  Future<void> _loadStatus() async {
    if (_loadingStatus || !ref.read(appVisibleProvider)) return;
    _loadingStatus = true;
    try {
      final status = await service?.getFailoverStatus();
      if (mounted &&
          !const DeepCollectionEquality().equals(_failoverStatus, status)) {
        setState(() => _failoverStatus = status);
      }
    } catch (_) {
      if (mounted) setState(() => _failoverStatus = null);
    } finally {
      _loadingStatus = false;
    }
  }

  Future<void> _loadAutoWdtt() async {
    final value = await service?.getManagedAutoWdtt(widget.profileId);
    if (!mounted) return;
    setState(() {
      _autoWdtt = value ?? false;
      _autoWdttLoaded = true;
    });
  }

  Future<void> _setAutoWdtt(bool value) async {
    final previous = _autoWdtt;
    setState(() => _autoWdtt = value);
    final saved =
        await service?.setManagedAutoWdtt(widget.profileId, value) ?? false;
    if (!saved && mounted) {
      setState(() => _autoWdtt = previous);
    }
  }

  @override
  void initState() {
    super.initState();
    _loadStatus();
    _loadAutoWdtt();
    _statusRefresh = Timer.periodic(const Duration(seconds: 2), (_) {
      _loadStatus();
    });
    _warpRefresh = Timer.periodic(const Duration(seconds: 30), (_) {
      _checkWarpIfSelected();
    });
    _probe = ref.read(outboundIpProbeProvider.notifier)..watch(routedOutbound);
    _refresh = Timer.periodic(const Duration(seconds: 20), (_) {
      if (ref.read(appVisibleProvider) &&
          ref.read(isStartProvider) &&
          !ref.read(suspendProvider)) {
        _probe.refresh(const [routedOutbound]);
      }
    });
  }

  @override
  void dispose() {
    _refresh?.cancel();
    _statusRefresh?.cancel();
    _warpRefresh?.cancel();
    _probe.unwatch(routedOutbound);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final id = widget.profileId;
    final profile = ref.watch(currentProfileProvider);
    final managed =
        profile?.isManaged == true &&
        isProvisioningSubscription(profile?.url ?? '');
    final group = wdttRouteGroupName(id, managed: managed);
    final modes = [
      WdttRouteMode.automatic,
      if (!managed || profile?.overrides.vlessEnabled == true)
        WdttRouteMode.vless,
      if (managed) WdttRouteMode.olcrtc,
      if (!managed || profile?.overrides.wdttEnabled == true)
        WdttRouteMode.wdtt,
    ];
    final selected =
        ref.watch(
          currentProfileProvider.select(
            (profile) => profile?.selectedMap[group],
          ),
        ) ??
        WdttRouteMode.automatic.proxyName(id);
    final active = ref.watch(isStartProvider) && !ref.watch(suspendProvider);
    final warpGroup = warpRouteGroupName(id);
    final hasWarp = ref
        .watch(proxiesTabStateProvider.select((state) => state.groups))
        .any((group) => group.name == warpGroup);
    final warpSelected = selected == warpGroup;
    if (warpSelected &&
        active &&
        !_warpChecking &&
        (_warpCheckedAt == null ||
            DateTime.now().difference(_warpCheckedAt!) >
                const Duration(seconds: 10))) {
      _scheduleWarpCheck();
    }
    final entry = ref.watch(
      outboundIpProbeProvider.select((state) => state.entryOf(routedOutbound)),
    );
    final route = ref.watch(routeTrackerProvider);
    final stamp = entry.stamp;
    final exits =
        active &&
            entry.value != null &&
            stamp != null &&
            stamp.proxied &&
            route.isFresh(stamp)
        ? stamp.hits.map((hit) => hit.exit)
        : const <String>[];
    final l10n = context.appLocalizations;
    final (status, tone) = !active
        ? (l10n.notRunning, DashboardChipTone.idle)
        : exits.any(
            (exit) => exit.startsWith('"${wdttTransportName(id)}" Socks5 '),
          )
        ? ('WDTT', DashboardChipTone.ok)
        : exits.any(
            (exit) => exit.startsWith('"${olcrtcTransportName(id)}" Socks5 '),
          )
        ? ('olcRTC', DashboardChipTone.ok)
        : exits.any(_vlessExit.hasMatch)
        ? ('VLESS', DashboardChipTone.ok)
        : exits.any((exit) => exit.startsWith('"DIRECT" Direct '))
        ? (l10n.direct, DashboardChipTone.warn)
        : entry.phase == ProbePhase.failed
        ? (l10n.serviceUnavailable, DashboardChipTone.warn)
        : (l10n.loading, DashboardChipTone.idle);
    final style = AppTextStyle.footnote.of(context, emphasized: true);
    final failover =
        active &&
            (_failoverStatus?['group'] == group ||
                _failoverStatus?['group'] == null)
        ? _failoverStatus
        : null;
    final nativeRoute = failover?['route'] as String?;
    final indicator = DashboardChip(
      label: nativeRoute ?? status,
      tone: nativeRoute != null ? DashboardChipTone.ok : tone,
    );
    final ip = entry.value?.ip;
    final quality = ip == null ? null : ref.watch(ipQualityProvider(ip)).value;
    final warpByExit =
        warpSelected &&
        active &&
        (quality?.organization?.toLowerCase().contains('cloudflare') ?? false);
    final warpWorking = warpByExit || _warpWorking == true;
    final warpFailed = !warpByExit && _warpWorking == false;
    final warpIndicator = warpSelected && active
        ? DashboardChip(
            label: warpWorking
                ? l10n.warpWorking
                : warpFailed
                ? l10n.warpNotWorking
                : l10n.warpChecking,
            tone: warpWorking
                ? DashboardChipTone.ok
                : warpFailed
                ? DashboardChipTone.warn
                : DashboardChipTone.idle,
          )
        : null;
    final controls = DashboardConnectedGroup(
      children: [
        for (final (index, mode) in modes.indexed)
          Expanded(
            child: DashboardConnectedButton(
              selected: selected == mode.proxyName(id),
              first: index == 0,
              last: index == modes.length - 1,
              outer: OutboundModeCard._outer,
              inner: 12,
              background: DashboardColors.of(context).tone,
              semanticLabel: _label(mode, l10n.auto),
              onTap: () {
                ref
                    .read(proxiesActionProvider.notifier)
                    .changeProxyDebounce(group, mode.proxyName(id));
                if (_warpWorking != null) {
                  setState(() {
                    _warpWorking = null;
                    _warpCheckedAt = null;
                  });
                }
              },
              builder: (color) => SizedBox(
                height: 44,
                child: Center(
                  child: Text(
                    _label(mode, l10n.auto),
                    style: style.copyWith(color: color),
                  ),
                ),
              ),
            ),
          ),
      ],
    );
    return DashboardCard(
      semanticLabel: l10n.outboundMode,
      padding: widget.compact ? const EdgeInsets.all(8) : null,
      child: Column(
        spacing: 12,
        children: [
          DashboardCardHeader(
            glyph: AppGlyphs.split,
            title: widget.simple ? l10n.routeSimple : l10n.outboundMode,
            leading: [indicator, ?warpIndicator],
          ),
          controls,
          if (managed) ...[
            Row(
              children: [
                Expanded(
                  child: Text(
                    l10n.wdttAutomatic,
                    style: AppTextStyle.body.of(context),
                  ),
                ),
                Switch(
                  value: _autoWdtt,
                  onChanged: _autoWdttLoaded ? _setAutoWdtt : null,
                ),
              ],
            ),
            Text(
              l10n.wdttAutomaticHint,
              style: AppTextStyle.footnote
                  .of(context)
                  .copyWith(color: context.colorScheme.onSurfaceVariant),
            ),
          ],
          DashboardByeDpiToggle(
            profileId: id,
            unavailable: failover?['byeDpiUnavailable'] == true,
            simple: widget.simple,
          ),
          if (hasWarp) ...[
            Row(
              children: [
                Expanded(
                  child: Text(
                    l10n.warpTitle,
                    style: AppTextStyle.body.of(context),
                  ),
                ),
                Switch(
                  value: warpSelected,
                  onChanged: (value) {
                    ref
                        .read(proxiesActionProvider.notifier)
                        .changeProxyDebounce(
                          group,
                          value
                              ? warpGroup
                              : WdttRouteMode.automatic.proxyName(id),
                        );
                    setState(() {
                      _warpWorking = null;
                      _warpCheckedAt = null;
                    });
                    if (value) _scheduleWarpCheck();
                  },
                ),
              ],
            ),
            Text(
              l10n.warpHint,
              style: AppTextStyle.footnote
                  .of(context)
                  .copyWith(color: context.colorScheme.onSurfaceVariant),
            ),
          ],
          if (widget.simple && !managed)
            Text(
              l10n.simpleRouteHint,
              style: AppTextStyle.footnote
                  .of(context)
                  .copyWith(color: context.colorScheme.onSurfaceVariant),
            )
          else if (active && !managed)
            DefaultTextStyle(
              style: AppTextStyle.footnote.of(context),
              child: failover != null
                  ? WdttStatusPanel(status: failover)
                  : Text(l10n.wdttChecking),
            ),
        ],
      ),
    );
  }

  String _label(WdttRouteMode mode, String auto) => switch (mode) {
    WdttRouteMode.automatic => auto,
    WdttRouteMode.vless => 'VLESS',
    WdttRouteMode.olcrtc => 'olcRTC',
    WdttRouteMode.wdtt => 'WDTT',
  };
}
