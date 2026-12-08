import type { EChartsCoreOption, ECharts } from 'echarts/core';
import { useEffect, useRef } from 'react';

/**
 * ECharts with the canvas renderer (ADR-0020: handles large series; LTTB sampling is enabled per
 * series by callers). ECharts is imported lazily so pages without charts don't download it.
 * {@code label} gives screen readers a summary, since a canvas has no accessible content.
 */
export function EChart({ option, label, height = 260 }: { option: EChartsCoreOption; label: string; height?: number }) {
  const container = useRef<HTMLDivElement>(null);
  const chart = useRef<ECharts | null>(null);

  useEffect(() => {
    let disposed = false;
    let observer: ResizeObserver | undefined;
    void import('./echartsCore').then((echarts) => {
      if (disposed || !container.current) return;
      chart.current = echarts.init(container.current, undefined, { renderer: 'canvas' });
      chart.current.setOption(option);
      observer = new ResizeObserver(() => chart.current?.resize());
      observer.observe(container.current);
    });
    return () => {
      disposed = true;
      observer?.disconnect();
      chart.current?.dispose();
      chart.current = null;
    };
    // Init once; option updates are applied by the effect below.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    chart.current?.setOption(option, { notMerge: true });
  }, [option]);

  return <div ref={container} role="img" aria-label={label} style={{ height }} className="w-full" />;
}
