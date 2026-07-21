import { HashRouter, Navigate, Route, Routes } from 'react-router-dom';
import styles from './App.module.css';
import { AppHeader } from './components/AppHeader';
import { RepositoryListPage } from './pages/RepositoryListPage';
import { RepositoryDetailPage } from './pages/RepositoryDetailPage';
import { MaterialDetailPage } from './pages/MaterialDetailPage';
import { NotFoundPage } from './pages/NotFoundPage';

// HashRouter (design doc week6-frontend-react.md §②-3-A): fragment-based routes are
// never sent to the server, so a deep-link reload/direct URL entry always just hits
// `GET /` -- no SPA-fallback controller needed on the Spring Boot side.
export default function App() {
  return (
    <HashRouter>
      <AppHeader />
      <main className={styles.main}>
        <Routes>
          <Route path="/" element={<Navigate to="/repositories" replace />} />
          <Route path="/repositories" element={<RepositoryListPage />} />
          <Route path="/repositories/:repositoryId" element={<RepositoryDetailPage />} />
          <Route
            path="/repositories/:repositoryId/materials/:materialId"
            element={<MaterialDetailPage />}
          />
          <Route path="*" element={<NotFoundPage />} />
        </Routes>
      </main>
    </HashRouter>
  );
}
