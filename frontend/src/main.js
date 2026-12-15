import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import 'element-plus/dist/index.css'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import {
  ArrowDown,
  ArrowRight,
  ArrowUp,
  Bottom,
  ChatDotRound,
  CircleCheck,
  CircleClose,
  Collection,
  Connection,
  Cpu,
  DataLine,
  Delete,
  Document,
  Download,
  Edit,
  EditPen,
  Expand,
  Failed,
  Fold,
  Key,
  List,
  Loading,
  MagicStick,
  Message,
  Monitor,
  Platform,
  Plus,
  Reading,
  Refresh,
  Right,
  Search,
  Setting,
  SwitchButton,
  Tools,
  Top,
  Upload,
  User,
  VideoPause,
  VideoPlay,
  WarningFilled,
} from '@element-plus/icons-vue'
import App from './App.vue'
import router from './router'
import './styles/index.css'

const USED_ICONS = {
  ArrowDown,
  ArrowRight,
  ArrowUp,
  Bottom,
  ChatDotRound,
  CircleCheck,
  CircleClose,
  Collection,
  Connection,
  Cpu,
  DataLine,
  Delete,
  Document,
  Download,
  Edit,
  EditPen,
  Expand,
  Failed,
  Fold,
  Key,
  List,
  Loading,
  MagicStick,
  Message,
  Monitor,
  Platform,
  Plus,
  Reading,
  Refresh,
  Right,
  Search,
  Setting,
  SwitchButton,
  Tools,
  Top,
  Upload,
  User,
  VideoPause,
  VideoPlay,
  WarningFilled,
}

const app = createApp(App)

for (const [key, component] of Object.entries(USED_ICONS)) {
  app.component(key, component)
}

app.use(createPinia())
app.use(router)
app.use(ElementPlus, { locale: zhCn })
app.mount('#app')
