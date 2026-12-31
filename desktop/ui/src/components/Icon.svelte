<script lang="ts">
  export type IconName =
    | 'status'
    | 'plans'
    | 'timer'
    | 'settings'
    | 'performance'
    | 'experiments'
    | 'reports'
    | 'refresh'
    | 'overlay'
    | 'eye'
    | 'memory'
    | 'benchmark'
    | 'stop'
    | 'download'
    | 'copy'
    | 'check'
    | 'warn'
    | 'shield'
    | 'plus'
    | 'edit'
    | 'trash'
    | 'lock'
    | 'clock'
    | 'sun'
    | 'moon';

  interface Props {
    name: IconName;
    size?: number;
  }

  let { name, size = 18 }: Props = $props();
</script>

<svg
  width={size}
  height={size}
  viewBox="0 0 16 16"
  fill="none"
  aria-hidden="true"
  class="hf-icon"
>
  {#if name === 'status'}
    <rect x="2" y="2" width="5" height="5" fill="currentColor" />
    <rect x="9" y="2" width="5" height="5" fill="currentColor" opacity="0.55" />
    <rect x="2" y="9" width="5" height="5" fill="currentColor" opacity="0.55" />
    <rect x="9" y="9" width="5" height="5" fill="currentColor" />
  {:else if name === 'plans'}
    <rect x="2" y="3" width="12" height="11" rx="1.5" stroke="currentColor" stroke-width="1.5" />
    <path d="M2 6.5h12M5.5 1.5V4M10.5 1.5V4" stroke="currentColor" stroke-width="1.5" stroke-linecap="square" />
    <rect x="4.5" y="8.8" width="2.5" height="2.5" fill="currentColor" />
    <rect x="9" y="8.8" width="2.5" height="2.5" fill="currentColor" opacity="0.6" />
  {:else if name === 'timer'}
    <circle cx="8" cy="9" r="5" stroke="currentColor" stroke-width="1.5" />
    <path d="M6 2h4M8 9V6.2M8 9l2 1.2" stroke="currentColor" stroke-width="1.5" stroke-linecap="square" />
  {:else if name === 'settings'}
    <circle cx="8" cy="8" r="2.2" stroke="currentColor" stroke-width="1.5" />
    <path
      d="M8 1.8v1.7M8 12.5v1.7M1.8 8h1.7M12.5 8h1.7M3.6 3.6l1.2 1.2M11.2 11.2l1.2 1.2M12.4 3.6l-1.2 1.2M4.8 11.2l-1.2 1.2"
      stroke="currentColor"
      stroke-width="1.5"
      stroke-linecap="square"
    />
  {:else if name === 'performance'}
    <rect x="2" y="10" width="2.5" height="4" fill="currentColor" />
    <rect x="6.75" y="6" width="2.5" height="8" fill="currentColor" />
    <rect x="11.5" y="2" width="2.5" height="12" fill="currentColor" />
  {:else if name === 'experiments'}
    <path d="M6 2h4v2H9v3.2l3.8 5.2A1 1 0 0 1 12 14H4a1 1 0 0 1-.8-1.6L7 7.2V4H6V2Z" stroke="currentColor" stroke-width="1.5" stroke-linejoin="round" />
    <rect x="5" y="10.5" width="6" height="1.5" fill="currentColor" />
  {:else if name === 'reports'}
    <rect x="3" y="2" width="10" height="12" rx="1.5" stroke="currentColor" stroke-width="1.5" />
    <rect x="5.5" y="5" width="5" height="1.5" fill="currentColor" />
    <rect x="5.5" y="8" width="5" height="1.5" fill="currentColor" />
    <rect x="5.5" y="11" width="3" height="1.5" fill="currentColor" />
  {:else if name === 'refresh'}
    <path d="M13 8a5 5 0 1 1-1.4-3.5L13 6" stroke="currentColor" stroke-width="1.6" stroke-linecap="square" />
    <path d="M13 2.5V6H9.5" stroke="currentColor" stroke-width="1.6" stroke-linecap="square" />
  {:else if name === 'overlay'}
    <rect x="2" y="3" width="12" height="10" rx="1" stroke="currentColor" stroke-width="1.5" />
    <rect x="5" y="6" width="6" height="4" fill="currentColor" />
  {:else if name === 'eye'}
    <path d="M1.5 8s2.5-4 6.5-4 6.5 4 6.5 4-2.5 4-6.5 4-6.5-4-6.5-4Z" stroke="currentColor" stroke-width="1.5" />
    <rect x="6.5" y="6.5" width="3" height="3" fill="currentColor" />
  {:else if name === 'memory'}
    <rect x="4" y="4" width="8" height="8" rx="1" stroke="currentColor" stroke-width="1.5" />
    <rect x="6.5" y="6.5" width="3" height="3" fill="currentColor" />
    <path d="M6 1.5V4M10 1.5V4M6 12v2.5M10 12v2.5M1.5 6H4M1.5 10H4M12 6h2.5M12 10h2.5" stroke="currentColor" stroke-width="1.4" />
  {:else if name === 'benchmark'}
    <path d="M3 12a5.5 5.5 0 1 1 10 0" stroke="currentColor" stroke-width="1.5" stroke-linecap="square" />
    <path d="M8 10L11 6.5" stroke="currentColor" stroke-width="1.6" stroke-linecap="square" />
    <rect x="7" y="9.5" width="2" height="2" fill="currentColor" />
  {:else if name === 'stop'}
    <rect x="3.5" y="3.5" width="9" height="9" fill="currentColor" />
  {:else if name === 'download'}
    <path d="M8 2.5v7.5M5 7.5 8 10.5l3-3M3 13h10" stroke="currentColor" stroke-width="1.6" stroke-linecap="square" />
  {:else if name === 'copy'}
    <rect x="5" y="5" width="8" height="9" rx="1" stroke="currentColor" stroke-width="1.5" />
    <path d="M3 11V3h8" stroke="currentColor" stroke-width="1.5" stroke-linecap="square" />
  {:else if name === 'check'}
    <path d="M3 8.5 6.5 12 13 4.5" stroke="currentColor" stroke-width="1.8" stroke-linecap="square" />
  {:else if name === 'warn'}
    <path d="M8 2.2 14 13H2L8 2.2Z" stroke="currentColor" stroke-width="1.5" stroke-linejoin="round" />
    <rect x="7.25" y="6" width="1.5" height="3.5" fill="currentColor" />
    <rect x="7.25" y="10.7" width="1.5" height="1.5" fill="currentColor" />
  {:else if name === 'shield'}
    <path d="M8 1.8 13.5 4v4.2c0 3-2.3 5.2-5.5 6-3.2-.8-5.5-3-5.5-6V4L8 1.8Z" stroke="currentColor" stroke-width="1.5" stroke-linejoin="round" />
    <path d="M5.5 8 7.3 9.8 10.8 6.3" stroke="currentColor" stroke-width="1.5" stroke-linecap="square" />
  {:else if name === 'plus'}
    <path d="M8 3v10M3 8h10" stroke="currentColor" stroke-width="1.8" stroke-linecap="square" />
  {:else if name === 'edit'}
    <path d="M11 2.5 13.5 5 6 12.5H3.5V10L11 2.5Z" stroke="currentColor" stroke-width="1.5" stroke-linejoin="round" />
  {:else if name === 'trash'}
    <path d="M3 4.5h10M6 4.5V3h4v1.5M5 4.5l.6 8.5h4.8l.6-8.5" stroke="currentColor" stroke-width="1.5" stroke-linejoin="round" />
  {:else if name === 'lock'}
    <rect x="3.5" y="7" width="9" height="6.5" rx="1" stroke="currentColor" stroke-width="1.5" />
    <path d="M5.5 7V5.2a2.5 2.5 0 0 1 5 0V7" stroke="currentColor" stroke-width="1.5" />
  {:else if name === 'clock'}
    <circle cx="8" cy="8" r="5.8" stroke="currentColor" stroke-width="1.5" />
    <path d="M8 4.8V8l2.5 1.5" stroke="currentColor" stroke-width="1.5" stroke-linecap="square" />
  {:else if name === 'sun'}
    <circle cx="8" cy="8" r="2.8" fill="currentColor" />
    <path d="M8 1.5v1.8M8 12.7v1.8M1.5 8h1.8M12.7 8h1.8M3.4 3.4l1.3 1.3M11.3 11.3l1.3 1.3M12.6 3.4l-1.3 1.3M4.7 11.3l-1.3 1.3" stroke="currentColor" stroke-width="1.5" stroke-linecap="square" />
  {:else if name === 'moon'}
    <path d="M11.8 10.6A5.2 5.2 0 0 1 5.4 4.2a5.5 5.5 0 1 0 6.4 6.4Z" stroke="currentColor" stroke-width="1.5" stroke-linejoin="round" />
  {/if}
</svg>

<style>
  .hf-icon {
    display: inline-block;
    flex-shrink: 0;
  }
</style>
