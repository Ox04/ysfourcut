import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useRemoteBooth } from '../remote/useRemoteBooth';
import { DEFAULT_DITHER_METHOD, type BleedModel, type StripOrientation } from '@ysfourcut/imaging';
import { ApiError, api, flowReport, isSessionLost, opsLog } from '../api/client';
import { reconnect, silentReconnect } from '../api/reconnect';
import { describeError } from '../api/contract';
import { CameraPreview } from '../camera/CameraPreview';
import { CAMERA_CHANGED, useCamera } from '../camera/useCamera';
import { useCaptureSession } from '../camera/useCaptureSession';
import { toPrintJobBitmap } from '../compose/printJobBitmap';
import { useStripComposition } from '../compose/useStripComposition';
import { photoToJpegBase64, useStylizedPhotos } from '../compose/useStylizedPhotos';
import type { StylizeInfoResponse } from '../api/contract';
import { usePrintJob } from '../print/usePrintJob';
import { decideCleanup } from '../print/sessionCleanup';
import { Button } from '../ui/Button';
import { TicketPanel } from '../ui/parts';
import { BoothShell, type BoothStep } from './BoothShell';
import { CaptureScreen } from './CaptureScreen';
import { EditScreen } from './EditScreen';
import { ResultScreen } from './ResultScreen';
import { StartScreen } from './StartScreen';
import { isIdleArmed, useIdleTimeout, resolveIdleTimeoutMs } from './useIdleTimeout';
import { usePrinterProfile } from './usePrinterProfile';
import { useVirtualFault } from './useVirtualFault';

import type { DeviceReadiness, EditSettings, ResultView, ShareView } from './types';
import { originalsJpegBase64, urlToBase64 } from '../compose/shareImages';

// 시작 → 카메라 → 4컷 → 편집 → 가상 출력 → 결과 → 다음 촬영을 한 화면 흐름으로 잇는다.
// 출력은 09번이 만든 최종 비트맵 하나를 그대로 보내며 제출 시점에 다시 합성하지 않는다.
// 성공 표시는 서버가 rendered를 확정하고 세 PNG를 모두 받은 뒤에만 만든다(print/printJobMachine).

const DEFAULT_SETTINGS: EditSettings = {
  frame: 'basic',
  brightness: 0,
  contrast: 0,
  caption: '',
  dither: DEFAULT_DITHER_METHOD,
};

/** 로컬(사용자 시간대) 기준 YYYY-MM-DD. 세션 시작 시 고정한다. */
function localDateString(): string {
  const now = new Date();
  const pad = (value: number) => String(value).padStart(2, '0');
  return `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())}`;
}

type CleanupState = {
  status: 'idle' | 'running' | 'blocked';
  message: string | null;
};


/** 촬영이 끝나면 자동으로 이 그림체로 바꾼다(관리자가 켜 두었고 이 그림체가 있을 때). 손님이 '사진 그대로'로 바꿀 수 있다. */
const DEFAULT_ART_STYLE = 'mascot';

/** 이 부스 화면(페이지)을 구분하는 짧은 번호. 회차 번호의 앞부분. */
const PAGE_ID = Math.random().toString(36).slice(2, 10).padEnd(8, '0');

export function BoothFlow({
  hostInstanceId = null,
  deviceRevision = 0,
  orientation = 'landscape',
  bleed = null,
  onPrintBusyChange,
}: {
  /** 실물 감열 번짐 모델. 장치·점검 패널에서 종이를 보며 맞춘다 */
  bleed?: BleedModel | null;
  /** 인쇄 배치. 장치·점검 패널에서 바꾼다 */
  orientation?: StripOrientation;
  /** 이번 세션을 시작할 때 본 호스트 인스턴스. 정리 실패 시 재시작 여부를 판단한다. */
  hostInstanceId?: string | null;
  /** 장치 패널에서 프로필·모의 오류를 바꾸면 증가한다. 서버 값을 다시 읽는다. */
  deviceRevision?: number;
  /** 출력 중에는 바깥 장치 패널의 설정 변경도 막는다. */
  onPrintBusyChange?: (busy: boolean) => void;
}) {
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const camera = useCamera();

  // 셀카처럼 좌우를 뒤집어 보여 준다. 캡처도 같은 규칙을 쓴다.
  const mirrored = true;
  const capture = useCaptureSession(videoRef, { mirrored });
  const print = usePrintJob();
  // 다른 화면(관리자)에서 프로필을 바꾸면 출력이 PROFILE_CHANGED로 거절된다. 그때 프로필을 다시 읽어
  // 새 폭으로 다시 합성하게 한다(안 그러면 같은 거절이 계속된다). 거절된 시도마다 한 번 읽는다.
  const profileReload = print.state.failure?.code === 'PROFILE_CHANGED' ? print.state.attempt : 0;
  const printer = usePrinterProfile(deviceRevision * 1000 + profileReload);
  // 실물 감열지는 점이 번진다. 가상 출력에는 번짐이 없으므로 일반 디더링을 쓴다.
  const physicalBleed = printer.paper?.printerMode === 'physical' ? bleed : null;
  const virtualFault = useVirtualFault(deviceRevision);

  const [settings, setSettings] = useState<EditSettings>(DEFAULT_SETTINGS);
  const [sessionDate, setSessionDate] = useState(localDateString);
  const [cleanup, setCleanup] = useState<CleanupState>({ status: 'idle', message: null });
  const [reprintArmed, setReprintArmed] = useState(false);
  // 리모컨에서 고른 장수 중 아직 안 뽑은 장. 한 장이 끝나면(rendered) 새 작업 번호로 다음 장을 접수한다.
  // 실패하면 남은 장을 버린다(자동 재출력 금지).
  const [copiesLeft, setCopiesLeft] = useState(0);
  // 데모 촬영이면 첫 칸 사진 한 장만 인쇄한다. 일반 촬영·전체 다시 찍기에서 해제한다.
  const [demoShot, setDemoShot] = useState(false);

  const filled = capture.slots.filter((slot) => slot.imageUrl !== null).length;
  const isCapturing = capture.state.status === 'countdown' || capture.state.status === 'capturing';
  const isComplete = capture.state.status === 'complete';
  const printPhase = print.state.phase;
  const showResult = printPhase !== 'idle';

  const step: BoothStep = showResult
    ? 'result'
    : isCapturing
      ? 'capture'
      : isComplete
        ? 'edit'
        : 'start';

  const photoUrls = useMemo(() => capture.slots.map((slot) => slot.imageUrl), [capture.slots]);
  const shotUrls = useMemo(
    () => (isComplete ? (demoShot ? photoUrls.slice(0, 1) : photoUrls) : []),
    [isComplete, demoShot, photoUrls],
  );

  // 93번: AI 그림체. 관리자가 켜 두었을 때만 고를 수 있다. null이면 사진 그대로.
  const [artInfo, setArtInfo] = useState<StylizeInfoResponse | null>(null);
  const [artStyle, setArtStyle] = useState<string | null>(DEFAULT_ART_STYLE);
  const [artRetry, setArtRetry] = useState(0);
  // 96번: 서버를 다시 켜서 세션이 사라지면 페이지를 다시 열지 않고 세션만 새로 받는다(손님 사진 유지).
  const [connection, setConnection] = useState<'ok' | 'reconnecting' | 'lost'>('ok');
  const onSessionLost = useCallback(() => {
    setConnection((current) => (current === 'ok' ? 'reconnecting' : current));
    void silentReconnect().then((ok) => {
      setConnection(ok ? 'ok' : 'lost');
      opsLog(ok ? 'info' : 'error', 'session', ok ? '부스가 서버 재시작 뒤 세션을 다시 받았어요' : '부스가 서버에 다시 연결하지 못했어요');
    });
  }, []);

  useEffect(() => {
    if (step !== 'edit') return;
    void api.stylizeInfo().then(setArtInfo, (e: unknown) => {
      setArtInfo(null);
      if (isSessionLost(e)) onSessionLost();
    });
  }, [step, deviceRevision, connection, onSessionLost]);
  const activeArt = artInfo?.ready && artInfo.styles.some((s) => s.id === artStyle) ? artStyle : null;
  // 95번: 손님 한 회차 번호. 이 화면(페이지) 번호 + 촬영 세션 번호. 관리자 회차 화면이 이걸로 묶는다.
  const flowId = `${PAGE_ID}-${capture.state.sessionId}`;
  const art = useStylizedPhotos(shotUrls, activeArt, artRetry, flowId);

  // 프로필이 바뀌면 원본에서 다시 합성한다(합성 결과를 늘리거나 줄이지 않는다).
  const strip = useStripComposition({
    photoUrls: activeArt ? (art.status === 'done' ? art.urls : []) : shotUrls,
    frame: settings.frame,
    orientation,
    brightness: settings.brightness,
    contrast: settings.contrast,
    bleed: physicalBleed,
    caption: settings.caption,
    dither: settings.dither,
    sessionDate,
    contentWidthDots: printer.paper?.contentWidthDots ?? null,
    limits: printer.paper?.limits ?? null,
    profileRevision: printer.paper?.revision ?? null,
  });

  const device: DeviceReadiness = useMemo(
    () => ({
      cameraReady: camera.status === 'ready',
      printReady: printer.paper !== null,
      printerMode: printer.paper?.printerMode ?? 'virtual',
      injectedFault: virtualFault.fault?.kind ?? null,
    }),
    [camera.status, printer.paper, virtualFault.fault],
  );

  // 시작 화면에서 미리 카메라를 준비해 첫 컷이 검은 프레임이 되지 않게 한다.
  useEffect(() => {
    if (camera.status === 'idle') {
      void camera.start();
    }
  }, [camera]);

  // 장치 패널에서 카메라를 바꾸면 시작 화면에서는 바로 다시 연다(촬영 중에는 다음 시작 때 바뀐다).
  const cameraStart = camera.start;
  useEffect(() => {
    const onChanged = () => {
      if (step === 'start') void cameraStart();
    };
    window.addEventListener(CAMERA_CHANGED, onChanged);
    return () => window.removeEventListener(CAMERA_CHANGED, onChanged);
  }, [step, cameraStart]);

  // 출력 중에는 바깥(장치 패널)의 설정 변경도 잠근다.
  useEffect(() => {
    onPrintBusyChange?.(print.isPrinting);
  }, [print.isPrinting, onPrintBusyChange]);

  // 모의 오류는 작업 하나에만 적용되고 자동으로 풀린다. 끝나면 실제 값을 다시 읽는다.
  const faultRefresh = virtualFault.refresh;
  useEffect(() => {
    if (printPhase === 'rendered' || printPhase === 'failed') faultRefresh();
  }, [printPhase, faultRefresh]);

  const onStart = useCallback(() => {
    setCleanup({ status: 'idle', message: null });
    if (camera.status !== 'ready') {
      void camera.start();
      return;
    }
    setSessionDate(localDateString());
    setDemoShot(false);
    capture.start();
  }, [camera, capture]);

  const onDemo = useCallback(() => {
    setSessionDate(localDateString());
    setDemoShot(true);
    void capture.demo();
  }, [capture]);

  /** 최종 비트맵을 그대로 PNG로 내려받는다. 서버로 보내는 것과 같은 픽셀이다. */
  const download = useCallback((url: string, name: string) => {
    // 문서에 붙인 뒤 눌러야 브라우저가 확실히 저장을 시작한다.
    const link = document.createElement('a');
    link.href = url;
    link.download = name;
    link.rel = 'noopener';
    document.body.appendChild(link);
    link.click();
    link.remove();
  }, []);

  const onSavePng = useCallback(() => {
    if (!strip.composition) return;
    download(strip.composition.previewUrl, `ysfourcut-${sessionDate}.png`);
  }, [download, strip.composition, sessionDate]);

  /**
   * 사진 저장(QR). 손님이 눌렀을 때만 흑백 AI 그림(인쇄와 같은 합성)과 원본 컬러 사진을 R2에 올리고
   * 24시간짜리 링크 두 개를 QR로 띄운다.
   */
  const [share, setShare] = useState<ShareView>({ status: 'idle' });
  const onShare = useCallback(async () => {
    const composition = strip.composition;
    if (!composition || share.status === 'working' || share.status === 'ready') return;
    setShare({ status: 'working' });
    try {
      const art = await urlToBase64(composition.previewUrl);
      const [artLink, photoLink] = await Promise.all([
        api.share('art', art.contentType, art.dataBase64),
        originalsJpegBase64(shotUrls.filter((url): url is string => url !== null)).then((data) =>
          api.share('photo', 'image/jpeg', data),
        ),
      ]);
      setShare({ status: 'ready', artUrl: artLink.url, photoUrl: photoLink.url });
      flowReport(flowId, { step: 'print', status: 'ok', message: '사진 저장 QR 만듦' });
    } catch (e) {
      const message = e instanceof ApiError ? describeError(e.detail) : '사진을 올리지 못했어요. 인터넷 연결을 확인해 주세요.';
      setShare({ status: 'error', message });
      opsLog('warn', 'share', `사진 저장 실패: ${message}`);
    }
  }, [strip.composition, share.status, shotUrls, flowId]);

  /**
   * 출력 클릭. 이 시점에 비트맵·프로필 revision·UUID를 고정한다.
   * 재합성하지 않고 09번이 만든 `composition.bitmap`을 그대로 보낸다.
   */
  const submitPrint = useCallback(() => {
    const composition = strip.composition;
    const paper = printer.paper;
    if (!composition || !paper || strip.isComposing) return;

    setReprintArmed(false);
    const clientJobId = crypto.randomUUID();
    // 95번: 합성에 쓴 값과 출력 작업 번호를 회차에 남긴다(관리자가 같은 값으로 다시 합성·출력).
    flowReport(flowId, {
      step: 'compose',
      status: 'ok',
      message: `합성 완료${activeArt ? ` (그림체 ${activeArt})` : ' (사진 그대로)'}`,
      settings: {
        frame: settings.frame,
        orientation,
        brightness: settings.brightness,
        contrast: settings.contrast,
        caption: settings.caption,
        dither: settings.dither,
        sessionDate,
        bleed: physicalBleed,
        artStyle: activeArt,
        cutCount: shotUrls.length,
      },
    });
    flowReport(flowId, { step: 'print', status: 'info', message: `출력 접수 ${clientJobId.slice(0, 8)}`, jobId: clientJobId });
    print.start({
      clientJobId,
      profileId: paper.profileId,
      profileRevision: paper.revision,
      bitmap: toPrintJobBitmap(composition.bitmap),
    });
  }, [print, printer.paper, strip.composition, strip.isComposing, flowId, activeArt, settings, orientation, sessionDate, physicalBleed, shotUrls.length]);

  /**
   * 확정된 실패 뒤의 재시도, 또는 완료 뒤의 명시적 다시 출력.
   * 완료 뒤에는 중복 안내를 한 번 보여 주고 두 번째 누름에서만 **새 UUID**로 접수한다.
   */
  const onReprint = useCallback(() => {
    if (printPhase === 'rendered' && !reprintArmed) {
      setReprintArmed(true);
      return;
    }
    submitPrint();
  }, [printPhase, reprintArmed, submitPrint]);

  // 한 장이 끝난(rendered) 순간에 다음 장을 접수한다. 접수하면 phase가 바로 바뀌어 같은 장을 두 번 보내지 않는다.
  useEffect(() => {
    if (copiesLeft <= 0) return;
    // eslint-disable-next-line react-hooks/set-state-in-effect -- 출력 작업 상태(외부)에 맞춰 남은 장을 줄인다.
    if (printPhase === 'failed') setCopiesLeft(0);
    else if (printPhase === 'rendered') {
      setCopiesLeft((n) => n - 1);
      submitPrint();
    }
  }, [printPhase, copiesLeft, submitPrint]);

  /**
   * 다음 촬영·유휴 정리. 서버 결과 정리와 브라우저 원본·합성·Blob URL 정리를 함께 한다.
   * 정리에 실패하면 화면 사진부터 지우되 다음 사용자를 시작하지 않는다.
   */
  const endSession = useCallback(async () => {
    if (print.isPrinting) return;

    setCleanup({ status: 'running', message: null });
    setReprintArmed(false);
    setCopiesLeft(0);
    setShare({ status: 'idle' });

    // ① 화면·브라우저부터 비운다. 원본 blob URL, 합성 결과, 서버 PNG Blob URL 모두.
    capture.cancel();
    print.reset();
    setSettings(DEFAULT_SETTINGS);
    setArtStyle(DEFAULT_ART_STYLE);

    // ② 서버 결과를 정리한다.
    let cleared: { clearedJobs: number; remainingJobs: number } | null = null;
    let clearErrorMessage: string | null = null;
    try {
      const response = await api.clearSessionArtifacts();
      cleared = { clearedJobs: response.clearedJobs, remainingJobs: response.remainingJobs };
    } catch (error) {
      clearErrorMessage = error instanceof ApiError ? describeError(error.detail) : '서버 결과를 정리하지 못했어요.';
    }

    // ③ 정리가 확인되지 않으면 호스트 재시작(캐시가 빈 새 인스턴스)인지 본다.
    let currentHostInstanceId: string | null = null;
    if (!cleared || cleared.remainingJobs !== 0) {
      try {
        currentHostInstanceId = (await api.health()).hostInstanceId;
      } catch {
        currentHostInstanceId = null;
      }
    }

    const decision = decideCleanup({
      clear: cleared,
      clearErrorMessage,
      sessionHostInstanceId: hostInstanceId,
      currentHostInstanceId,
    });

    setCleanup({
      status: decision.canStartNext ? 'idle' : 'blocked',
      message: decision.canStartNext ? null : decision.message,
    });
  }, [capture, hostInstanceId, print]);

  // 유휴 정리(기본 120초). 출력이 끝나지 않은 동안에는 켜지 않는다.
  const idleTimeoutMs = useMemo(
    () =>
      resolveIdleTimeoutMs(
        typeof window === 'undefined' ? '' : window.location.search,
        import.meta.env.DEV,
      ),
    [],
  );
  const idleArmed = isIdleArmed({
    filled,
    printPhase,
    isCapturing,
    isPrinting: print.isPrinting,
    cleanupIdle: cleanup.status === 'idle',
    // AI 변환·합성을 기다리며 화면만 보는 손님을 지우지 않는다.
    waiting: art.status === 'working' || strip.isComposing,
  });

  useIdleTimeout(idleArmed, idleTimeoutMs, () => void endSession());

  // 정리가 막히면(서버 잠깐 끊김) 10초마다 스스로 다시 정리한다. 직원이 없어도 다음 손님을 받게.
  useEffect(() => {
    if (cleanup.status !== 'blocked') return;
    const timer = window.setTimeout(() => void endSession(), 10_000);
    return () => window.clearTimeout(timer);
  }, [cleanup.status, cleanup.message, endSession]);

  // 출력이 세션 만료로 거절됐으면 세션을 새로 받는다(그 뒤 '다시 시도'는 새 작업 번호라 중복 없음).
  const printFailureCode = print.state.failure?.code;
  useEffect(() => {
    if (printFailureCode !== 'SESSION_INVALID' && printFailureCode !== 'SESSION_REQUIRED') return;
    const timer = window.setTimeout(onSessionLost, 0);
    return () => window.clearTimeout(timer);
  }, [printFailureCode, onSessionLost]);

  const previewMessage = activeArt && art.status === 'working'
    ? `${artInfo?.styles.find((s) => s.id === activeArt)?.name ?? '그림'}(으)로 바꾸는 중이에요`
    : activeArt && art.status === 'error'
      ? (art.message ?? '그림으로 바꾸지 못했어요.')
      : strip.error
    ? strip.error.message
    : printer.isLoading
      ? '프린터 설정을 읽는 중이에요.'
      : printer.paper === null
        ? (printer.error ?? '로컬 프로그램과 연결하면 인쇄 크기에 맞춰 만들어요.')
        : undefined;

  const printReady = printer.paper !== null && strip.composition !== null && !strip.isComposing;
  const printBlockedReason =
    printer.paper === null
      ? (printer.error ?? '로컬 프로그램과 연결해야 출력할 수 있어요.')
      : strip.isComposing
        ? '미리보기를 만드는 중이에요. 잠시만 기다려 주세요.'
        : (strip.error?.message ?? '아직 보낼 네컷이 준비되지 않았어요.');

  /** 서버가 알려 준 상태만 쓴다. 화면에서 성공을 만들어 내지 않는다. */
  const result: ResultView = useMemo(() => {
    const status = print.state.status;
    const physical = status?.isPhysical ?? false;
    const physicalFailure =
      status?.state === 'failed_before_submit' || status?.state === 'outcome_unknown';
    const state =
      printPhase === 'rendered'
        ? status?.state === 'submitted'
          ? 'submitted'
          : 'rendered'
        : printPhase === 'failed'
          ? // 서버 실패든 결과 이미지 수신 실패든 사용자에게는 확정된 실패다(성공을 표시하지 않는다).
            // 실물의 불명확 상태는 종이 확인 안내가 달라야 하므로 그대로 넘긴다.
            physical && physicalFailure
            ? status.state
            : 'virtual_failed'
          : printPhase === 'loading-images'
            ? 'rendering'
            : (status?.state ?? 'accepted');

    return {
      state,
      images: print.state.images,
      layout: status?.layout ?? null,
      failureMessage: print.state.failure ? describeError(print.state.failure) : undefined,
      isPartial: print.state.isPartial,
      physical,
    };
  }, [print.state.failure, print.state.images, print.state.isPartial, print.state.status, printPhase]);

  // 95번: 손님 화면에서 난 문제를 관리자 운영 로그로(글자만). 같은 문구는 opsLog가 10초에 한 번만 보낸다.
  const cameraError = camera.status === 'error' ? camera.error?.message : null;
  useEffect(() => {
    if (cameraError) opsLog('error', 'camera', `카메라 오류: ${cameraError}`);
  }, [cameraError]);
  useEffect(() => {
    if (capture.captureError) opsLog('error', 'capture', `촬영 오류: ${capture.captureError}`);
  }, [capture.captureError]);
  const artError = activeArt && art.status === 'error' ? (art.message ?? 'AI 변환 실패') : null;
  useEffect(() => {
    if (artError) opsLog('warn', 'stylize', `손님 화면 AI 변환 실패(${activeArt}): ${artError}`);
  }, [artError, activeArt]);
  const composeError = strip.error?.message ?? null;
  useEffect(() => {
    if (!composeError) return;
    opsLog('error', 'compose', `합성 오류: ${composeError}`);
    flowReport(flowId, { step: 'compose', status: 'error', message: `합성 오류: ${composeError}` });
  }, [composeError, flowId]);
  const printFailure = print.state.failure ? describeError(print.state.failure) : null;
  useEffect(() => {
    if (!printFailure) return;
    opsLog('warn', 'print', `손님 화면 출력 실패 표시: ${printFailure}`);
    flowReport(flowId, { step: 'print', status: 'error', message: `출력 실패: ${printFailure}` });
  }, [printFailure, flowId]);
  const printerError = printer.error ?? null;
  useEffect(() => {
    if (printerError) opsLog('warn', 'printer', `프린터 설정 읽기 실패: ${printerError}`);
  }, [printerError]);

  // 95번(운영자 요청): 찍은 컷 원본을 서버 보관함에 남긴다. 같은 사진은 한 번만 보낸다.
  const uploadedRef = useRef(new Set<string>());
  useEffect(() => {
    capture.slots.forEach((slot, index) => {
      const url = slot.imageUrl;
      if (!url || uploadedRef.current.has(url)) return;
      uploadedRef.current.add(url);
      photoToJpegBase64(url, 1280)
        .then((base64) => api.uploadPhoto(`cut-${index + 1}`, base64, { flowId, cut: index + 1 }))
        .catch((e: unknown) => opsLog('warn', 'archive', `컷 ${index + 1} 원본을 보관함에 못 보냈어요`, String(e)));
    });
  }, [capture.slots, flowId]);

  // 94번: 리모컨(토스 프론트·PC 브라우저). 화면 버튼과 같은 조건에서만 같은 동작을 한다.
  useRemoteBooth(
    {
      step,
      cameraReady: camera.status === 'ready',
      cut: capture.state.targetCut ?? Math.min(filled + 1, capture.slots.length),
      cuts: demoShot ? 1 : capture.slots.length,
      countdown: capture.state.status === 'countdown' ? capture.state.secondsLeft : null,
      demo: demoShot,
      printReady,
      printing: print.isPrinting || copiesLeft > 0,
      copiesLeft,
      share: share.status,
      result: step === 'result' ? result.state : null,
      message: step === 'result' ? (result.failureMessage ?? null) : (previewMessage ?? null),
      styles: artInfo?.ready ? artInfo.styles.map(({ id, name }) => ({ id, name })) : [],
      artStyle: activeArt,
      artWorking: art.status === 'working',
    },
    {
      start: () => {
        if (step !== 'start') return;
        // 정리가 막혀 있으면 리모컨의 시작으로 다시 정리한다(토스 화면에는 정리 버튼이 없다).
        if (cleanup.status === 'blocked') void endSession();
        else if (cleanup.status === 'idle') onStart();
      },
      demo: () => step === 'start' && cleanup.status === 'idle' && camera.status === 'ready' && onDemo(),
      style: (id) => step === 'edit' && artInfo?.ready && setArtStyle(id && id !== 'photo' ? id : null),
      retake: () => {
        if (step !== 'edit') return;
        setDemoShot(false);
        capture.retakeAll();
      },
      // arg: 장수(1~3). 없으면 한 장.
      print: (arg) => {
        const copies = Math.min(3, Math.max(1, Number(arg) || 1));
        if (step === 'edit' && printReady) {
          setCopiesLeft(copies - 1);
          submitPrint();
        } else if (step === 'result' && !print.isPrinting) {
          setCopiesLeft(copies - 1);
          submitPrint();
        }
      },
      share: () => step === 'result' && void onShare(),
      home: () => {
        if (step === 'capture') capture.cancel();
        else if (step === 'edit' || step === 'result') void endSession();
      },
    },
    onSessionLost,
  );

  const resultNotice = print.state.status?.simulation?.injectedFault
    ? `이 작업에는 모의 오류(${print.state.status.simulation.injectedFault})가 주입돼 있었어요. 실제 장치 상태가 아니에요.`
    : reprintArmed
      ? '이미 한 장을 만들었어요. 한 번 더 누르면 새 작업 번호로 다시 만들어요.'
      : null;

  return (
    <BoothShell step={step} device={device}>
      {connection === 'lost' && (
        <TicketPanel className="booth-flow__cleanup" title="서버와 연결이 끊겼어요">
          <p role="alert">부스 프로그램(서버)이 꺼졌거나 다시 켜지는 중이에요. 몇 초마다 스스로 다시 연결해요.</p>
          <Button variant="quiet" onClick={() => reconnect(null)}>
            지금 다시 연결(화면 새로 열기)
          </Button>
        </TicketPanel>
      )}
      {cleanup.status !== 'idle' && (
        <TicketPanel
          className="booth-flow__cleanup"
          title={cleanup.status === 'blocked' ? '정리하지 못했어요' : '정리 중'}
        >
          <p role={cleanup.status === 'blocked' ? 'alert' : 'status'}>
            {cleanup.message ?? '이전 촬영을 정리하는 중이에요…'}
          </p>
          {cleanup.status === 'blocked' && (
            <Button variant="primary" onClick={() => void endSession()}>
              다시 정리하기
            </Button>
          )}
        </TicketPanel>
      )}

      {step === 'start' && cleanup.status === 'idle' && (
        <div className="booth-flow__start">
          <StartScreen
            device={{
              ...device,
              printBlockedReason:
                capture.captureError ??
                (camera.status === 'error' ? camera.error?.message : undefined) ??
                printer.error ??
                undefined,
            }}
            onStart={onStart}
          />
          {/* 카메라 준비 상태·오류는 시작 화면에서 미리 보여 준다. 스트림은 촬영 예열을 위해 유지한다. */}
          <figure className="booth-flow__camera-status">
            <div className="booth-flow__camera-frame">
              <CameraPreview
                videoRef={videoRef}
                stream={camera.stream}
                status={camera.status}
                error={camera.error}
                mirrored={mirrored}
                onRetry={() => void camera.start()}
              />
            </div>
            <figcaption className="booth-flow__camera-caption">
              카메라 확인용 미리보기
              {/* 시연용 지름길: 지금 한 장으로 보정이 조금씩 다른 네 컷을 만든다. */}
              <Button
                variant="quiet"
                className="booth-flow__demo"
                disabled={camera.status !== 'ready'}
                onClick={onDemo}
              >
                데모 촬영
              </Button>
            </figcaption>
          </figure>
        </div>
      )}

      {step === 'capture' && (
        <CaptureScreen
          preview={
            <CameraPreview
              videoRef={videoRef}
              stream={camera.stream}
              status={camera.status}
              error={camera.error}
              mirrored={mirrored}
              onRetry={() => void camera.start()}
            />
          }
          slots={capture.slots}
          currentCut={capture.state.targetCut ?? Math.min(filled + 1, capture.slots.length)}
          countdownSeconds={capture.state.status === 'countdown' ? capture.state.secondsLeft : null}
          isFlashing={capture.isFlashing}
          captureError={capture.captureError}
          onCancel={capture.cancel}
        />
      )}

      {step === 'edit' && (
        <EditScreen
          slots={capture.slots}
          settings={settings}
          sessionDate={sessionDate}
          preview={
            strip.composition
              ? {
                  // 실물이면 번짐까지 계산한 종이 모습을 보여 준다(저장·인쇄는 원래 비트맵).
                  url: strip.composition.simulatedUrl ?? strip.composition.previewUrl,
                  layout: strip.composition.layout,
                }
              : null
          }
          isComposing={strip.isComposing}
          previewMessage={previewMessage}
          printReady={printReady}
          printBlockedReason={printBlockedReason}
          physical={printer.paper?.printerMode === 'physical'}
          dotsPerMm={printer.paper?.dotsPerMmX ?? null}
          onChange={setSettings}
          art={
            artInfo?.ready
              ? {
                  styles: artInfo.styles,
                  value: activeArt,
                  working: art.status === 'working',
                  failed: art.status === 'error',
                  onChange: setArtStyle,
                  onRetry: () => setArtRetry((value) => value + 1),
                }
              : null
          }
          onRetakeCut={capture.retakeCut}
          onRetakeAll={() => {
            setDemoShot(false);
            capture.retakeAll();
          }}
          onSavePng={onSavePng}
          onPrint={submitPrint}
        />
      )}

      {step === 'result' && (
        <ResultScreen
          result={result}
          busy={print.isPrinting || cleanup.status === 'running'}
          notice={resultNotice}
          share={share}
          onShare={() => void onShare()}
          onReprint={onReprint}
          onNextSession={() => void endSession()}
        />
      )}
    </BoothShell>
  );
}
