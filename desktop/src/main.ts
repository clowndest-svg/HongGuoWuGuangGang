import { createApp } from 'vue';
import App from './App.vue';
import './styles/main.css';

const app = createApp(App);
app.config.errorHandler = error => {
  window.dispatchEvent(new CustomEvent('app-error', { detail: error }));
};
app.mount('#app');
