// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

'use client'

import { Bell, Search, HelpCircle, LogOut, ChevronDown, Menu, X, Moon, Sun, UserRound, Star } from 'lucide-react'
import { useSession, signOut } from 'next-auth/react'
import Link from 'next/link'
import { useEffect, useRef, useState } from 'react'
import { hasPermission, ROLE_LABELS } from '@/lib/auth/roles'
import { useLanguage } from '@/lib/i18n/LanguageContext'
import { useTheme } from '@/lib/theme/useTheme'
import { usePathname } from 'next/navigation'
import { currentNavigation, isNavLocked } from '@/lib/navigation/catalog'
import { useNavigationPreferences } from '@/lib/navigation/preferences'
import { CAPTURE_VIEW } from '@/lib/navigation/viewFilters'
import { CommandPalette } from '@/components/search/CommandPalette'
import { VulnPostureBadge } from '@/components/layout/VulnPostureBadge'
import * as Dialog from '@radix-ui/react-dialog'
import type { PinnedView } from '@/lib/navigation/preferences'
import styles from './Header.module.css'

interface BuildInfo { version: string; gitSha: string; buildDate: string }

export function Header({ mobileNavOpen, onMenuToggle }: { mobileNavOpen?: boolean; onMenuToggle?: () => void }) {
  const { data: session } = useSession()
  const pathname = usePathname()
  const [pinDraft, setPinDraft] = useState<PinnedView | null>(null)
  const preferences = useNavigationPreferences()
  const destination = currentNavigation(pathname)
  const supportsSavedFilters = pathname === '/accounts' || pathname === '/transactions'
  const pinCurrentView = () => {
    if (!destination || destination.href !== pathname) return
    window.dispatchEvent(new Event(CAPTURE_VIEW))
    const href = window.location.pathname + window.location.search
    const filtered = window.location.search.length > 0
    const existing = preferences.pins.find(pin => pin.href === href)
    if (existing) { preferences.togglePin(existing); return }
    setPinDraft({ href, pathname, label: t(destination.nameCs, destination.nameEn) + (filtered ? t(' · filtrovaný pohled', ' · filtered view') : '') })
  }
  useEffect(() => {
    if (destination) preferences.recordPage(destination.href)
  // Record only a route transition; preference changes must not reorder history.
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [pathname, session?.user?.id])
  const [menuOpen, setMenuOpen] = useState(false)
  const { theme, toggle: toggleTheme } = useTheme()
  const [paletteOpen, setPaletteOpen] = useState(false)
  const mobileMenuRef = useRef<HTMLButtonElement>(null)
  const userMenuButtonRef = useRef<HTMLButtonElement>(null)
  const userMenuRef = useRef<HTMLDivElement>(null)
  const wasUserMenuOpen = useRef(false)
  const wasMobileNavOpen = useRef(false)
  const { language, setLanguage, t } = useLanguage()
  const [build, setBuild] = useState<BuildInfo | null>(null)

  useEffect(() => {
    if (wasMobileNavOpen.current && !mobileNavOpen) mobileMenuRef.current?.focus()
    wasMobileNavOpen.current = Boolean(mobileNavOpen)
  }, [mobileNavOpen])

  // Keep the small account menu keyboard-complete: focus enters the menu,
  // Escape/outside click closes it, and focus returns to the opener. Without
  // this, keyboard users can land behind the menu and lose their place.
  useEffect(() => {
    if (menuOpen) {
      wasUserMenuOpen.current = true
      const frame = requestAnimationFrame(() => userMenuRef.current?.querySelector<HTMLElement>('[role="menuitem"]')?.focus())
      const onKeyDown = (event: KeyboardEvent) => {
        if (event.key === 'Escape') {
          event.preventDefault()
          setMenuOpen(false)
        }
      }
      const onPointerDown = (event: PointerEvent) => {
        if (!userMenuRef.current?.contains(event.target as Node) && !userMenuButtonRef.current?.contains(event.target as Node)) setMenuOpen(false)
      }
      window.addEventListener('keydown', onKeyDown)
      document.addEventListener('pointerdown', onPointerDown)
      return () => {
        cancelAnimationFrame(frame)
        window.removeEventListener('keydown', onKeyDown)
        document.removeEventListener('pointerdown', onPointerDown)
      }
    }
    if (wasUserMenuOpen.current) userMenuButtonRef.current?.focus()
    wasUserMenuOpen.current = menuOpen
  }, [menuOpen])

  useEffect(() => {
    let mounted = true
    fetch('/api/build-info', { cache: 'no-store' })
      .then(r => r.ok ? r.json() : null)
      .then(d => { if (mounted && d) setBuild(d) })
      .catch(() => {})
    return () => { mounted = false }
  }, [])

  // ⌘K / Ctrl+K opens the palette anywhere in the app.
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault()
        setPaletteOpen(o => !o)
      }
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [])

  const user = session?.user
  const roles: string[] = user?.roles ?? []
  // Show highest-privilege role badge
  const primaryRole = ['ROLE_ADMIN', 'ROLE_SUPERVISOR', 'ROLE_COMPLIANCE', 'ROLE_KYC_REVIEWER', 'ROLE_KYC_OPENER', 'ROLE_KYC', 'ROLE_PAYMENTS', 'ROLE_RISK', 'ROLE_FINANCE', 'ROLE_TREASURY_APPROVER', 'ROLE_TREASURY_DEALER', 'ROLE_AUDITOR', 'ROLE_OPERATOR', 'ROLE_VIEWER']
    .find(r => roles.includes(r))
  const roleInfo = primaryRole ? ROLE_LABELS[primaryRole] : null
  const canReadDocs = hasPermission(roles, 'docs:view')
  const canViewApprovals = hasPermission(roles, 'approvals:view')
  const canViewSystem = hasPermission(roles, 'system:view')

  return (
    <header className={styles.header}>
      <button
        type="button"
        ref={mobileMenuRef}
        className={styles.mobileMenu}
        aria-label={mobileNavOpen ? t('Zavřít navigaci', 'Close navigation') : t('Otevřít navigaci', 'Open navigation')}
        aria-expanded={mobileNavOpen}
        aria-controls="admin-sidebar"
        onClick={onMenuToggle}
      >
        {mobileNavOpen ? <X size={18} aria-hidden="true" /> : <Menu size={18} aria-hidden="true" />}
      </button>
      {/* Search — ADR-0228 D3: the painted placeholder is now a real palette. */}
      <button
        type="button"
        onClick={() => setPaletteOpen(true)}
        aria-label={t('Rychlé hledání (⌘K): Najít stránku, klienta nebo se zeptat…', 'Quick search (⌘K): Find a page, customer or ask…')}
        aria-keyshortcuts="Meta+K Control+K"
        className={styles.searchTrigger}
      >
        <Search size={14} aria-hidden="true" />
        <span style={{ fontSize: '13px' }}>{t('Najít stránku, klienta nebo se zeptat…', 'Find a page, customer or ask…')}</span>
        {' '}<kbd aria-hidden="true" style={{
          fontSize: '10px', padding: '1px 5px',
          background: 'var(--surface-3)', border: '1px solid var(--border)',
          borderRadius: '4px', color: 'var(--text-secondary)', fontFamily: 'inherit',
        }}>(⌘K)</kbd>
      </button>
      <CommandPalette open={paletteOpen} onClose={() => setPaletteOpen(false)} />

      {destination?.href === pathname && !isNavLocked(destination, roles) && <button type="button"
        onClick={pinCurrentView} className={styles.headerLink}
        aria-label={t('Připnout nebo odepnout aktuální pohled', 'Pin or unpin current view')}
        title={supportsSavedFilters ? t('Uložit stránku včetně aktuálních filtrů do mého prostoru', 'Save the page and current filters to my workspace') : t('Uložit stránku do mého prostoru', 'Save the page to my workspace')}>
        <Star size={16} aria-hidden="true" fill={preferences.pins.some(pin => pin.pathname === pathname) ? 'currentColor' : 'none'} />
      </button>}
      <Dialog.Root open={pinDraft !== null} onOpenChange={value => { if (!value) setPinDraft(null) }}>
        <Dialog.Portal>
          <Dialog.Overlay style={{ position: 'fixed', inset: 0, zIndex: 110, background: 'rgba(0,0,0,.35)' }} />
          <Dialog.Content style={{ position: 'fixed', zIndex: 111, left: '50%', top: '25vh', transform: 'translateX(-50%)', width: 380, maxWidth: '90vw', padding: 24, borderRadius: 12, border: '1px solid var(--border)', background: 'var(--surface)', boxShadow: 'var(--shadow-lg)' }}>
            <Dialog.Title style={{ fontSize: 16, fontWeight: 600 }}>{t('Připnout pohled', 'Pin view')}</Dialog.Title>
            <Dialog.Description style={{ fontSize: 12, color: 'var(--text-secondary)', margin: '8px 0 16px' }}>{t('Pojmenujte si zkratku. Uloží se v tomto prohlížeči pro váš účet.', 'Name your shortcut. It is saved in this browser for your account.')} {supportsSavedFilters ? t('Zahrnuje aktuálně zadané filtry.', 'Includes the currently entered filters.') : t('Uloží se odkaz na stránku.', 'Saves a link to the page.')}</Dialog.Description>
            <form onSubmit={event => { event.preventDefault(); if (pinDraft?.label.trim()) { preferences.togglePin({ ...pinDraft, label: pinDraft.label.trim() }); setPinDraft(null) } }}>
              <label style={{ fontSize: 12 }}>{t('Název pohledu', 'View name')}<input value={pinDraft?.label ?? ''} maxLength={100} onChange={event => setPinDraft(current => current ? { ...current, label: event.target.value } : null)} style={{ width: '100%', marginTop: 6, padding: 10, background: 'var(--surface)', color: 'var(--text-primary)', border: '1px solid var(--border)', borderRadius: 6 }} /></label>
              {preferences.pins.length >= 12 && <p role="status" style={{ fontSize: 12 }}>{t('Máte připnutých 12 pohledů. Nejprve některý odepněte.', 'You have 12 pinned views. Unpin one first.')}</p>}
              <div style={{ display: 'flex', justifyContent: 'flex-end', gap: 8, marginTop: 18 }}>
                <Dialog.Close type="button" className="btn btn-secondary">{t('Zrušit', 'Cancel')}</Dialog.Close>
                <button type="submit" className="btn btn-primary" disabled={!pinDraft?.label.trim() || preferences.pins.length >= 12}>{t('Připnout', 'Pin')}</button>
              </div>
            </form>
          </Dialog.Content>
        </Dialog.Portal>
      </Dialog.Root>
      {/* Actions */}
      <div className={styles.actions}>
        {/* ADR-0408 D3: live vulnerability posture; detail page needs vulns:detail. */}
        {user && hasPermission(roles, 'security:view') && <VulnPostureBadge canOpenDetail={hasPermission(roles, 'vulns:detail')} />}
        {build && (
          <Link
            href="/docs/release-notes/admin-ui"
            title={
              `admin-ui ${build.version}` +
              `\ngit: ${build.gitSha}` +
              `\nbuilt: ${build.buildDate}` +
              `\n\n${t('Klikni pro poznámky k vydání', 'Click for release notes')}`
            }
            style={{
              fontFamily: 'JetBrains Mono, ui-monospace, monospace',
              fontSize: '10px',
              padding: '3px 8px',
              marginRight: '6px',
              borderRadius: '10px',
              background: 'var(--surface-3)',
              color: 'var(--text-secondary)',
              border: '1px solid var(--border)',
              letterSpacing: '0.02em',
              cursor: 'pointer',
              textDecoration: 'none',
            }}
            onMouseEnter={e => (e.currentTarget.style.borderColor = 'var(--accent)')}
            onMouseLeave={e => (e.currentTarget.style.borderColor = 'var(--border)')}
          >
            v{build.version}
            {build.gitSha && build.gitSha !== 'unknown' && (
              <span style={{ marginLeft: '6px' }}>
                {build.gitSha.slice(0, 7)}
              </span>
            )}
          </Link>
        )}
        {/* Theme (#9831): the `.dark` tokens existed and nothing could apply them. */}
        <button
          type="button"
          aria-label={theme === 'dark'
            ? t('Přepnout na světlý motiv', 'Switch to the light theme')
            : t('Přepnout na tmavý motiv', 'Switch to the dark theme')}
          title={t('Přepnout motiv', 'Switch theme')}
          aria-pressed={theme === 'dark'}
          onClick={toggleTheme}
          style={{
            width: '32px', height: '32px', display: 'flex', alignItems: 'center', justifyContent: 'center',
            borderRadius: '6px', border: 'none', background: 'transparent',
            color: 'var(--text-secondary)', cursor: 'pointer', transition: 'background 0.12s',
          }}
          onMouseEnter={e => (e.currentTarget.style.background = 'var(--surface-3)')}
          onMouseLeave={e => (e.currentTarget.style.background = 'transparent')}
        >
          {theme === 'dark'
            ? <Sun size={15} aria-hidden="true" />
            : <Moon size={15} aria-hidden="true" />}
        </button>
        <button
          type="button"
          aria-label={`${language.toUpperCase()}: ${t('Přepnout na angličtinu', 'Switch to Czech')}`}
          title={t('Přepnout jazyk', 'Switch language')}
          onClick={() => setLanguage(language === 'en' ? 'cs' : 'en')}
          style={{
            width: '32px', height: '32px', display: 'flex', alignItems: 'center', justifyContent: 'center',
            borderRadius: '6px', border: 'none', background: 'transparent',
            color: 'var(--text-secondary)', cursor: 'pointer', transition: 'background 0.12s',
            fontSize: '12px', fontWeight: 600,
          }}
          onMouseEnter={e => (e.currentTarget.style.background = 'var(--surface-3)')}
          onMouseLeave={e => (e.currentTarget.style.background = 'transparent')}
        >
          {language.toUpperCase()}
        </button>
        {canReadDocs && <HeaderLink href="/docs" label={t('Nápověda a dokumentace', 'Help and documentation')}><HelpCircle size={15} aria-hidden="true" /></HeaderLink>}
        {canViewApprovals && <HeaderLink href="/approvals" label={t('Schvalování', 'Approvals')}><Bell size={15} aria-hidden="true" /></HeaderLink>}
        <div style={{ width: '1px', height: '20px', background: 'var(--border)', margin: '0 6px' }} />

        {/* User menu */}
        <div style={{ position: 'relative' }}>
          <button
            type="button"
            ref={userMenuButtonRef}
            onClick={() => setMenuOpen(v => !v)}
            aria-expanded={menuOpen}
            aria-haspopup="menu"
            aria-controls={menuOpen ? 'admin-user-menu' : undefined}
            aria-label={`${user?.name ?? user?.email ?? 'User'}${roleInfo ? ` ${roleInfo.label}` : ''}: ${t('Otevřít uživatelskou nabídku', 'Open user menu')}`}
            style={{
              display: 'flex', alignItems: 'center', gap: '8px',
              padding: '4px 8px 4px 4px', border: 'none', borderRadius: '20px', cursor: 'pointer',
              transition: 'background 0.12s',
              background: menuOpen ? 'var(--surface-3)' : 'transparent',
              font: 'inherit', textAlign: 'left',
            }}
            onMouseEnter={e => (e.currentTarget.style.background = 'var(--surface-3)')}
            onMouseLeave={e => { if (!menuOpen) e.currentTarget.style.background = 'transparent' }}
          >
            <div aria-hidden="true" style={{
              width: '26px', height: '26px', background: 'var(--accent-text)', borderRadius: '50%',
              display: 'flex', alignItems: 'center', justifyContent: 'center',
              fontSize: '11px', fontWeight: 700, color: 'var(--surface-1)', flexShrink: 0,
            }}><UserRound size={15} aria-hidden="true" /></div>
            <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'flex-start' }}>
              <span style={{ fontSize: '12px', fontWeight: 600, color: 'var(--text-primary)', lineHeight: 1.2 }}>
                {user?.name ?? user?.email ?? 'User'}
              </span>
              {' '}{roleInfo && (
                <span style={{
                  fontSize: '10px', fontWeight: 600, lineHeight: 1.2,
                  color: roleInfo.color,
                }}>
                  {roleInfo.label}
                </span>
              )}
            </div>
            <ChevronDown aria-hidden="true" size={12} style={{ color: 'var(--text-tertiary)', marginLeft: '2px' }} />
          </button>

          {/* Dropdown */}
          {menuOpen && (
            <div id="admin-user-menu" ref={userMenuRef} role="menu" aria-label={t('Uživatelská nabídka', 'User menu')} style={{
              position: 'absolute', top: 'calc(100% + 6px)', right: 0,
              width: '240px', background: 'var(--surface)', border: '1px solid var(--border)',
              borderRadius: '10px', boxShadow: 'var(--shadow-lg)', padding: '8px',
              zIndex: 100,
            }}>
              {/* User info */}
              <div style={{ padding: '8px 10px 12px', borderBottom: '1px solid var(--border)', marginBottom: '6px' }}>
                <div style={{ fontSize: '13px', fontWeight: 600, color: 'var(--text-primary)' }}>
                  {user?.name ?? 'User'}
                </div>
                <div style={{ fontSize: '11px', color: 'var(--text-tertiary)', marginBottom: '8px' }}>
                  {user?.email}
                </div>
                {/* Role badges */}
                <div style={{ display: 'flex', flexWrap: 'wrap', gap: '4px' }}>
                  {roles.filter(r => r.startsWith('ROLE_')).map(r => {
                    const info = ROLE_LABELS[r]
                    if (!info) return null
                    return (
                      <span key={r} style={{
                        fontSize: '10px', fontWeight: 600, padding: '2px 7px',
                        borderRadius: '10px', background: info.bg, color: info.color,
                        border: `1px solid ${info.color}22`,
                      }}>{info.label}</span>
                    )
                  })}
                </div>
              </div>

              {/* Sign out — federated (ADR-0080 P1 / F-AUTH-04): clear the local session AND
                  the Keycloak SSO session, otherwise navigating Back silently re-authenticates. */}
              <button
                type="button"
                role="menuitem"
                onClick={async () => {
                  setMenuOpen(false)
                  let kcLogoutUrl: string | null = null
                  try {
                    const r = await fetch('/api/auth/federated-logout', { cache: 'no-store' })
                    if (r.ok) kcLogoutUrl = (await r.json()).url
                  } catch { /* fall back to local logout below */ }
                  await signOut({ redirect: false })
                  window.location.href = kcLogoutUrl ?? '/auth/login'
                }}
                style={{
                  width: '100%', display: 'flex', alignItems: 'center', gap: '8px',
                  padding: '8px 10px', borderRadius: '6px', border: 'none',
                  background: 'transparent', color: '#dc2626', fontSize: '13px',
                  fontWeight: 500, cursor: 'pointer', transition: 'background 0.12s',
                }}
                onMouseEnter={e => (e.currentTarget.style.background = '#fef2f2')}
                onMouseLeave={e => (e.currentTarget.style.background = 'transparent')}
              >
                <LogOut size={14} aria-hidden="true" />
                {t('Odhlásit se', 'Sign out')}
              </button>
            </div>
          )}
        </div>
      </div>
    </header>
  )
}

function HeaderLink({ href, label, children }: { href: string; label: string; children: React.ReactNode }) {
  return (
    <Link href={href} aria-label={label} title={label} className={styles.headerLink}>
      {children}
    </Link>
  )
}
