<template>
  <svg class="hero-art" viewBox="0 0 205 128" fill="none" aria-hidden="true">
    <defs>
      <linearGradient id="face" x1="0" x2=".9" y2=".8">
        <stop stop-color="#e8fcff"/><stop offset=".5" stop-color="#8ecdff"/><stop offset="1" stop-color="#347bff"/>
      </linearGradient>
      <linearGradient id="edge">
        <stop stop-color="#559eff"/><stop offset=".46" stop-color="#2967f6"/>
        <stop offset=".54" stop-color="#0846db"/><stop offset="1" stop-color="#66d4ff"/>
      </linearGradient>
      <linearGradient id="glass" x1=".2" x2=".8" y2="1">
        <stop stop-color="#fff" stop-opacity=".96"/><stop offset=".52" stop-color="#b7dcff"/>
        <stop offset="1" stop-color="#5b97fd"/>
      </linearGradient>
      <radialGradient id="shadow"><stop stop-color="#005eff" stop-opacity=".6"/><stop offset="1" stop-color="#005eff" stop-opacity="0"/></radialGradient>
      <path id="plate" d="M-43-5 -9-22Q0-26 9-22L43-5Q53 0 43 5L9 22Q0 26-9 22L-43 5Q-53 0-43-5Z"/>
      <path id="side" d="M-48 0V7Q-48 10-43 12L-9 29Q0 33 9 29L43 12Q48 10 48 7V0Z"/>
      <pattern id="dots" width="13" height="13" patternUnits="userSpaceOnUse">
        <circle cx="1" cy="1" r=".8" fill="#528efa" opacity=".34"/>
      </pattern>
    </defs>
    <path fill="url(#dots)" d="M0 0h205v128H0z"/>
    <g stroke="#77afff" stroke-width="1.2" stroke-linecap="round" opacity=".7">
      <path d="M0 51h24l72 36m32 10 32 16h20l30 15M12 92h20l28-14h35m58-26 36-18h21M143 91l48-24h20"/>
      <path d="M24 26h16l40 20m51-28 24-12h30M59 125l18-9h29l22-11 49-25h23" opacity=".65"/>
      <path d="M157 55l21-11h26M45 101l20-10" stroke="white"/>
    </g>
    <g fill="#509afa" stroke="#f2fcff" stroke-width="1.6">
      <circle cx="44" cy="61" r="3"/><circle cx="32" cy="92" r="3"/>
      <circle cx="178" cy="44" r="3.5"/><circle cx="186" cy="80" r="3"/>
    </g>
    <ellipse cx="113" cy="101" rx="73" ry="26" fill="url(#shadow)"/>
    <g transform="translate(112 81)" stroke-width="1">
      <use href="#side" fill="url(#edge)" stroke="#9bbfff"/>
      <use href="#plate" fill="url(#face)" stroke="white"/>
      <g transform="translate(0 -19)">
        <use href="#side" fill="url(#edge)" stroke="#85beff"/>
        <use href="#plate" fill="url(#glass)" stroke="white"/>
      </g>
      <g transform="translate(0 -38)">
        <use href="#side" fill="url(#edge)" stroke="#b2d8ff"/>
        <use href="#plate" fill="url(#face)" stroke="white" stroke-width="1.6"/>
        <use href="#plate" transform="scale(.83)" fill="#2777ff" fill-opacity=".58" stroke="#e3f5ff"/>
        <path d="m-20 0 10 5L1-7 10 5l10-5" stroke="white" stroke-linejoin="round" stroke-width="3.5" stroke-linecap="round"/>
      </g>
      <path d="m-39-29 6 3m-6 16 6 3m-6 16 6 3" stroke="#c3ffff" stroke-width="2.2" stroke-linecap="round"/>
    </g>
  </svg>
</template>
