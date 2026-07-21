import { Link } from 'react-router-dom';
import styles from './AppHeader.module.css';

/**
 * App-wide title bar (task spec "헤더(codelearn + 새로고침·레포 등록)"). The 새로고침/레포
 * 등록 controls themselves live on `RepositoryListPage` -- they only make sense there
 * (there is nothing meaningful to "새로고침" from e.g. a material-detail screen), so this
 * component only carries the constant part of the header: the title, linking home.
 */
export function AppHeader() {
  return (
    <header className={styles.header}>
      <div className={styles.inner}>
        <h1 className={styles.title}>
          <Link to="/repositories">codelearn</Link>
        </h1>
      </div>
    </header>
  );
}
