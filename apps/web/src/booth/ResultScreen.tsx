import { useEffect, useState } from 'react';
import QRCode from 'qrcode';
import { Button } from '../ui/Button';
import { StatusBadge } from '../ui/parts';
import { ReceiptViewer } from './ReceiptViewer';
import type { ResultView, ShareView } from './types';

function Qr({ url, label }: { url: string; label: string }) {
  const [src, setSrc] = useState<string | null>(null);
  useEffect(() => {
    let live = true;
    void QRCode.toDataURL(url, { width: 360, margin: 1, errorCorrectionLevel: 'M' }).then((data) => live && setSrc(data));
    return () => {
      live = false;
    };
  }, [url]);
  return (
    <figure className="result__qr">
      {src ? <img src={src} alt={`${label} 받는 QR`} /> : <div className="result__qr-empty" />}
      <figcaption>{label}</figcaption>
    </figure>
  );
}

/**
 * 결과 화면. 서버가 만든 PNG가 도착하기 전에는 어떤 성공 표현도 하지 않는다.
 * 상태 문구는 SERVICE_DESIGN 9절의 상태표를 따른다.
 */
export function ResultScreen({
  result,
  busy = false,
  notice,
  share,
  onShare,
  onReprint,
  onNextSession,
}: {
  result: ResultView;
  /** 저장·재출력·정리 요청이 진행 중일 때 */
  busy?: boolean;
  /** 중복 출력 안내·정리 결과 등 한 줄 알림 */
  notice?: string | null;
  /** 사진 저장(QR) 상태 */
  share: ShareView;
  /** 사용자가 눌렀을 때만 사진을 올리고 QR을 띄운다 */
  onShare: () => void;
  /** 중복 안내 후 새 작업 번호로 접수하는 명시적 재출력 */
  onReprint: () => void;
  onNextSession: () => void;
}) {
  const { state, physical = false } = result;
  const inProgress = state === 'accepted' || state === 'rendering' || state === 'submitting';
  const rendered = state === 'rendered' || state === 'submitted';
  const failed =
    state === 'virtual_failed' || state === 'failed_before_submit' || state === 'outcome_unknown';

  return (
    <div className="result">
      {inProgress && (
        <div className="result__progress" role="status">
          <div className="result__spinner" aria-hidden="true" />
          <h2 className="result__progress-title">
            {state === 'accepted' ? '출력 준비 중…' : physical ? '프린터로 보내는 중…' : '가상 영수증을 만드는 중…'}
          </h2>
          <p className="result__progress-hint">서버가 영수증을 다 만들면 여기에 보여 드려요.</p>
        </div>
      )}

      {rendered && (
        <>
          <div className="result__done" role="status">
            {physical ? (
              <>
                <StatusBadge tone="virtual">프린터로 보냈어요</StatusBadge>
                <p className="result__done-hint">종이가 나왔는지 확인해 주세요. 아래는 서버가 만든 미리보기예요.</p>
              </>
            ) : (
              <>
                <StatusBadge tone="virtual">가상 영수증을 만들었어요</StatusBadge>
                <p className="result__done-hint">실제 종이가 아니라 서버가 만든 가상 결과예요.</p>
              </>
            )}
          </div>
          <ReceiptViewer images={result.images} layout={result.layout} animateEject />
        </>
      )}

      {failed && (
        <div className="result__failed" role="alert">
          <h2>
            {state === 'outcome_unknown'
              ? '출력 결과를 확인할 수 없어요'
              : physical
                ? '출력하지 못했어요'
                : '가상 출력에 실패했어요'}
          </h2>
          <p>{result.failureMessage ?? '다시 시도해 주세요.'}</p>
          {result.isPartial && result.images.content && (
            <details className="result__partial">
              <summary>실패 지점까지의 진단 이미지 보기 (완성본 아님)</summary>
              <img src={result.images.content} alt="실패 지점까지 그려진 진단용 부분 이미지" />
            </details>
          )}
        </div>
      )}

      <div className="result__actions">
        {rendered && (
          <>
            {share.status !== 'ready' && (
              <Button variant="secondary" disabled={busy || share.status === 'working'} onClick={onShare}>
                {share.status === 'working' ? '사진 올리는 중…' : '사진 저장'}
              </Button>
            )}
            <Button variant="secondary" disabled={busy} onClick={onReprint}>
              다시 출력
            </Button>
          </>
        )}
        {failed && (
          <Button variant="primary" disabled={busy} onClick={onReprint}>
            다시 시도
          </Button>
        )}
        <Button
          variant={rendered ? 'primary' : 'quiet'}
          size={rendered ? 'lg' : 'md'}
          disabled={busy || inProgress}
          onClick={onNextSession}
        >
          다음 촬영
        </Button>
      </div>
      {share.status === 'ready' && (
        <div className="result__share" role="status">
          <div className="result__qrs">
            <Qr url={share.artUrl} label="AI 그림 (흑백)" />
            <Qr url={share.photoUrl} label="원본 사진" />
          </div>
          <p className="result__lock-hint">휴대폰 카메라로 찍으면 사진을 받을 수 있어요. 링크는 24시간 뒤에 사라져요.</p>
        </div>
      )}
      {share.status === 'error' && (
        <p className="result__lock-hint" role="alert">
          {share.message}
        </p>
      )}
      {notice && (
        <p className="result__lock-hint" role="status">
          {notice}
        </p>
      )}
      {inProgress && (
        <p className="result__lock-hint" role="status">
          출력이 끝나기 전에는 다음 촬영을 시작할 수 없어요.
        </p>
      )}
    </div>
  );
}
