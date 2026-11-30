import { createRoot } from 'react-dom/client'
import './style.css'
import { AccountApp } from './account'

const ROOT_ID = 'root'

// 将单用户对话页面挂载到现有入口。
createRoot(document.getElementById(ROOT_ID)!).render(<AccountApp />)
