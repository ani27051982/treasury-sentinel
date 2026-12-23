// Author: Animesh Kumar Dubey
import { useState, type KeyboardEvent, type PointerEvent } from "react";
import type { Hour, Line } from "./api";
import { count, day as dayName, money, short } from "./format";

const WIDTH = 720;
const HEIGHT = 250;
const LEFT = 62;
const RIGHT = 12;
const TOP = 12;
const BOTTOM = 26;
const INNER = WIDTH - LEFT - RIGHT;

/** Round steps, so that the axis reads 2, 4, 6 and not 1.7, 3.4, 5.1. */
export function ticks(low: number, high: number): number[] {
  const rough = (high - low) / 4 || 1;
  const power = 10 ** Math.floor(Math.log10(rough));
  const step = [1, 2, 5, 10].map((factor) => factor * power).find((candidate) => candidate >= rough)!;
  const found = [];
  for (let at = Math.ceil(low / step) * step; at <= high; at += step) found.push(at);
  return found;
}

/** Moves the marked position with the pointer and with the arrow keys. */
function useMark(size: number, place: (x: number) => number) {
  const [mark, setMark] = useState<number>();
  return {
    mark,
    events: {
      tabIndex: 0,
      onPointerMove: (event: PointerEvent<SVGSVGElement>) => {
        const box = event.currentTarget.getBoundingClientRect();
        setMark(Math.min(Math.max(place(((event.clientX - box.left) / (box.width || 1)) * WIDTH), 0), size - 1));
      },
      onPointerLeave: () => setMark(undefined),
      onBlur: () => setMark(undefined),
      onKeyDown: (event: KeyboardEvent) => {
        const step = { ArrowRight: 1, ArrowLeft: -1 }[event.key];
        if (step) setMark((old) => Math.min(Math.max((old ?? (step > 0 ? -1 : size)) + step, 0), size - 1));
      },
    },
  };
}

function Numbers({ head, rows }: { head: string[]; rows: string[][] }) {
  return (
    <details className="numbers">
      <summary>Show the numbers</summary>
      <table>
        <thead><tr>{head.map((name) => <th key={name} scope="col">{name}</th>)}</tr></thead>
        <tbody>{rows.map((row) => <tr key={row[0]}>{row.map((cell, i) => <td key={head[i]}>{cell}</td>)}</tr>)}</tbody>
      </table>
    </details>
  );
}

/** The forecast as a band with its middle line, the smallest allowed balance, and a second line for a what-if. */
export function Fan({ days, minimum, changed, label }: { days: Line[]; minimum: number; changed?: Line[]; label: string }) {
  const shown = changed ?? days;
  const all = [...days, ...shown].flatMap((d) => [d.low, d.high]).concat(minimum);
  const [low, high] = [Math.min(...all), Math.max(...all)];
  const room = (high - low) * 0.08 || 1;
  const y = (value: number) => TOP + ((high + room - value) / (high - low + 2 * room)) * (HEIGHT - TOP - BOTTOM);
  const gap = INNER / Math.max(days.length - 1, 1);
  const x = (index: number) => LEFT + index * gap;
  const path = (values: number[]) => values.map((value, i) => `${i ? "L" : "M"}${x(i).toFixed(1)},${y(value).toFixed(1)}`).join("");
  const { mark, events } = useMark(days.length, (at) => Math.round((at - LEFT) / gap));
  const band = `${path(shown.map((d) => d.high))}${shown.map((d, i) => `L${x(i).toFixed(1)},${y(d.low).toFixed(1)}`).reverse().join("")}Z`;
  const rows: [string, string, number][] = [];
  if (mark !== undefined) {
    if (changed) rows.push(["second", "With the changes", changed[mark].middle], ["first", "Forecast", days[mark].middle]);
    else rows.push(["first", "Expected", days[mark].middle]);
    rows.push(["band", "Low", shown[mark].low], ["band", "High", shown[mark].high]);
  }
  return (
    <figure className="chart">
      <figcaption className="legend">
        <span><i className="key first" />{changed ? "Forecast" : "Expected balance"}</span>
        {changed && <span><i className="key second" />With the changes</span>}
        <span><i className={`key band ${changed ? "second" : "first"}`} />80 of 100 days fall in here</span>
        <span><i className="key limit" />Minimum {short(minimum)}</span>
      </figcaption>
      <svg viewBox={`0 0 ${WIDTH} ${HEIGHT}`} role="img" aria-label={label} {...events}>
        {ticks(low - room, high + room).map((value) => (
          <g key={value}>
            <line className="grid" x1={LEFT} x2={WIDTH - RIGHT} y1={y(value)} y2={y(value)} />
            <text className="axis" x={LEFT - 8} y={y(value) + 4} textAnchor="end">{short(value)}</text>
          </g>
        ))}
        {days.map((d, i) => (
          <text key={d.day} className="axis" x={x(i)} y={HEIGHT - 7} textAnchor={i === 0 ? "start" : i === days.length - 1 ? "end" : "middle"}>
            {dayName(d.day).replace(",", "")}
          </text>
        ))}
        <path className={`area ${changed ? "second" : "first"}`} d={band} />
        <line className="limit" x1={LEFT} x2={WIDTH - RIGHT} y1={y(minimum)} y2={y(minimum)} />
        <path className="line first" d={path(days.map((d) => d.middle))} />
        {changed && <path className="line second" d={path(changed.map((d) => d.middle))} />}
        {mark !== undefined && <line className="cross" x1={x(mark)} x2={x(mark)} y1={TOP} y2={HEIGHT - BOTTOM} />}
      </svg>
      {mark !== undefined && (
        <div className="tip" role="status" style={{ left: `${(x(mark) / WIDTH) * 100}%` }}>
          <b>{dayName(days[mark].day)}</b>
          {rows.map(([look, name, value]) => (
            <span key={name}><i className={`key ${look}`} /><strong>{money(value)}</strong> {name}</span>
          ))}
        </div>
      )}
      <Numbers head={["Day", "Low", "Expected", "High"]} rows={shown.map((d) => [dayName(d.day), money(d.low), money(d.middle), money(d.high)])} />
    </figure>
  );
}

/** Payments of the last 24 hours, with the held ones on top. */
export function Hours({ hours }: { hours: Hour[] }) {
  const most = Math.max(...hours.map((h) => h.payments), 4);
  const bottom = HEIGHT - BOTTOM;
  const y = (value: number) => bottom - (value / most) * (bottom - TOP);
  const wide = INNER / hours.length;
  const { mark, events } = useMark(hours.length, (at) => Math.floor((at - LEFT) / wide));
  const name = (hour: string) => new Date(hour).toLocaleTimeString("en-GB", { hour: "2-digit", minute: "2-digit" });
  return (
    <figure className="chart">
      <figcaption className="legend">
        <span><i className="key box first" />Passed</span>
        <span><i className="key box second" />Held for people</span>
      </figcaption>
      <svg viewBox={`0 0 ${WIDTH} ${HEIGHT}`} role="img" aria-label="Payments of each of the last 24 hours" {...events}>
        {ticks(0, most).filter(Number.isInteger).map((value) => (
          <g key={value}>
            <line className="grid" x1={LEFT} x2={WIDTH - RIGHT} y1={y(value)} y2={y(value)} />
            <text className="axis" x={LEFT - 8} y={y(value) + 4} textAnchor="end">{count(value)}</text>
          </g>
        ))}
        {hours.map((h, i) => {
          const passed = h.payments - h.held;
          const at = { x: LEFT + i * wide + 2, width: wide - 4 };
          return (
            <g key={h.hour} className={mark === i ? "bar marked" : "bar"}>
              {passed > 0 && <rect className="first" {...at} y={y(passed)} height={bottom - y(passed)} rx={3} />}
              {h.held > 0 && <rect className="second" {...at} y={y(h.payments)} height={Math.max(y(passed) - y(h.payments) - (passed ? 2 : 0), 2)} rx={3} />}
              {i % 4 === 3 && <text className="axis" x={at.x + at.width / 2} y={HEIGHT - 7} textAnchor="middle">{name(h.hour)}</text>}
            </g>
          );
        })}
      </svg>
      {mark !== undefined && (
        <div className="tip" role="status" style={{ left: `${((LEFT + (mark + 0.5) * wide) / WIDTH) * 100}%` }}>
          <b>From {name(hours[mark].hour)}</b>
          <span><i className="key first" /><strong>{count(hours[mark].payments - hours[mark].held)}</strong> Passed</span>
          <span><i className="key second" /><strong>{count(hours[mark].held)}</strong> Held for people</span>
        </div>
      )}
      <Numbers head={["From", "Payments", "Held"]} rows={hours.map((h) => [name(h.hour), count(h.payments), count(h.held)])} />
    </figure>
  );
}
