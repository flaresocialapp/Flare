import SwiftUI
import UIKit
@preconcurrency import KotlinSharedUI
import FlareAppleCore
import FlareAppleUI

/// Swipeable home timeline tabs. Pages are created on first show and kept, so each tab keeps its position.
struct HomeTimelinePager<Page: View>: UIViewControllerRepresentable {
    let tabs: [UiTimelineTabItem]
    let selectedTabID: String
    let onSelectTab: (String) -> Void
    @ViewBuilder let page: (_ tab: UiTimelineTabItem, _ isActive: Bool) -> Page

    // Each page has its own UIHostingController, so forward what is injected above the home screen.
    @Environment(\.openURL) private var openURL
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.networkKind) private var networkKind
    @Environment(\.aiConfig) private var aiConfig
    @Environment(\.translateConfig) private var translateConfig
    @Environment(\.appSettings) private var appSettings
    @Environment(\.globalAppearance) private var globalAppearance
    @Environment(\.timelineAppearance) private var timelineAppearance
    @Environment(\.launchSessionChallenge) private var launchSessionChallenge
    @Environment(\.timelineMediaActionHandler) private var timelineMediaActionHandler
    @Environment(\.tabBarNotificationCenter) private var tabBarNotificationCenter

    func makeCoordinator() -> Coordinator {
        Coordinator()
    }

    func makeUIViewController(context: Context) -> HomeTimelinePagerViewController {
        let controller = HomeTimelinePagerViewController()
        apply(to: controller, context: context)
        return controller
    }

    func updateUIViewController(_ controller: HomeTimelinePagerViewController, context: Context) {
        apply(to: controller, context: context)
    }

    static func dismantleUIViewController(_ controller: HomeTimelinePagerViewController, coordinator: Coordinator) {
        controller.onSelectedPageChanged = nil
        controller.releaseContentScrollView()
    }

    private func apply(to controller: HomeTimelinePagerViewController, context: Context) {
        let pageIDs = tabs.map(homeTimelinePageID(for:))
        let selectedIndex = tabs.firstIndex { $0.id == selectedTabID } ?? 0
        let inactiveNotificationCenter = context.coordinator.inactiveNotificationCenter
        var rootViews: [String: AnyView] = [:]
        for (index, tab) in tabs.enumerated() {
            let isActive = index == selectedIndex
            rootViews[pageIDs[index]] = AnyView(
                page(tab, isActive)
                    .environment(\.openURL, openURL)
                    .dynamicTypeSize(dynamicTypeSize)
                    .environment(\.networkKind, networkKind)
                    .environment(\.aiConfig, aiConfig)
                    .environment(\.translateConfig, translateConfig)
                    .environment(\.appSettings, appSettings)
                    .environment(\.globalAppearance, globalAppearance)
                    .environment(\.timelineAppearance, timelineAppearance)
                    .environment(\.launchSessionChallenge, launchSessionChallenge)
                    .environment(\.timelineMediaActionHandler, timelineMediaActionHandler)
                    // Only the visible tab reacts to tab bar taps; nil would fall back to .default.
                    .environment(
                        \.tabBarNotificationCenter,
                        isActive ? tabBarNotificationCenter : inactiveNotificationCenter
                    )
            )
        }
        controller.onSelectedPageChanged = { index in
            guard tabs.indices.contains(index), tabs[index].id != selectedTabID else { return }
            onSelectTab(tabs[index].id)
        }
        controller.setPages(ids: pageIDs, rootViews: rootViews, selectedIndex: selectedIndex)
    }

    final class Coordinator {
        let inactiveNotificationCenter = NotificationCenter()
    }
}

func homeTimelinePageID(for tab: UiTimelineTabItem) -> String {
    "\(tab.id):\(tab.contentSourceKey)"
}

final class HomeTimelinePagerViewController: UIViewController,
    UIPageViewControllerDataSource,
    UIPageViewControllerDelegate {
    private let pageViewController = UIPageViewController(
        transitionStyle: .scroll,
        navigationOrientation: .horizontal
    )
    private var pageIDs: [String] = []
    private var rootViews: [String: AnyView] = [:]
    private var pages: [String: HomeTimelinePageViewController] = [:]
    private var selectedPageID: String?
    private weak var pageScrollView: UIScrollView?
    private weak var appliedContentScrollView: UIScrollView?
    private var contentScrollViewOwners: [WeakViewController] = []
    var onSelectedPageChanged: ((Int) -> Void)?

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .clear
        pageViewController.dataSource = self
        pageViewController.delegate = self
        addChild(pageViewController)
        pageViewController.view.backgroundColor = .clear
        pageViewController.view.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(pageViewController.view)
        NSLayoutConstraint.activate([
            pageViewController.view.topAnchor.constraint(equalTo: view.topAnchor),
            pageViewController.view.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            pageViewController.view.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            pageViewController.view.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])
        pageViewController.didMove(toParent: self)
        pageScrollView = pageViewController.view.subviews.compactMap { $0 as? UIScrollView }.first
        // The status bar scrolls the visible timeline, not the pager.
        pageScrollView?.scrollsToTop = false
        updatePageScrollEnabled()
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        updateContentScrollView(force: true)
    }

    override func didMove(toParent parent: UIViewController?) {
        super.didMove(toParent: parent)
        if parent == nil {
            releaseContentScrollView()
        } else {
            updateContentScrollView(force: true)
        }
    }

    func setPages(ids: [String], rootViews: [String: AnyView], selectedIndex: Int) {
        loadViewIfNeeded()
        let pagesChanged = pageIDs != ids
        pageIDs = ids
        self.rootViews = rootViews
        for id in pages.keys where rootViews[id] == nil {
            pages.removeValue(forKey: id)
        }
        for (id, page) in pages {
            if let rootView = rootViews[id] {
                page.rootView = rootView
            }
        }
        updatePageScrollEnabled()

        guard ids.indices.contains(selectedIndex) else {
            selectedPageID = nil
            return
        }
        let targetID = ids[selectedIndex]
        let visibleID = (pageViewController.viewControllers?.first as? HomeTimelinePageViewController)?.id
        // Leave a running swipe or animated jump to the same page alone.
        guard pagesChanged || targetID != selectedPageID || visibleID == nil else { return }

        let previousIndex = selectedPageID.flatMap { ids.firstIndex(of: $0) }
        selectedPageID = targetID
        let animated = !pagesChanged && visibleID != nil && visibleID != targetID && view.window != nil
        let direction: UIPageViewController.NavigationDirection =
            selectedIndex >= (previousIndex ?? selectedIndex) ? .forward : .reverse
        pageViewController.setViewControllers(
            [page(at: selectedIndex)],
            direction: direction,
            animated: animated
        ) { [weak self] _ in
            self?.updateContentScrollView(force: true)
        }
        updateContentScrollView(force: true)
    }

    func pageViewController(
        _ pageViewController: UIPageViewController,
        viewControllerBefore viewController: UIViewController
    ) -> UIViewController? {
        guard let index = index(of: viewController), index > 0 else { return nil }
        return page(at: index - 1)
    }

    func pageViewController(
        _ pageViewController: UIPageViewController,
        viewControllerAfter viewController: UIViewController
    ) -> UIViewController? {
        guard let index = index(of: viewController), index + 1 < pageIDs.count else { return nil }
        return page(at: index + 1)
    }

    func pageViewController(
        _ pageViewController: UIPageViewController,
        didFinishAnimating finished: Bool,
        previousViewControllers: [UIViewController],
        transitionCompleted completed: Bool
    ) {
        guard completed,
              let visiblePage = pageViewController.viewControllers?.first as? HomeTimelinePageViewController,
              let index = pageIDs.firstIndex(of: visiblePage.id) else { return }
        selectedPageID = visiblePage.id
        updateContentScrollView(force: true)
        onSelectedPageChanged?(index)
    }

    func releaseContentScrollView() {
        for owner in contentScrollViewOwners {
            guard let controller = owner.controller else { continue }
            if controller.contentScrollView(for: .top) === appliedContentScrollView {
                controller.setContentScrollView(nil, for: .top)
            }
            if controller.contentScrollView(for: .bottom) === appliedContentScrollView {
                controller.setContentScrollView(nil, for: .bottom)
            }
        }
        contentScrollViewOwners = []
        appliedContentScrollView = nil
    }

    private func page(at index: Int) -> HomeTimelinePageViewController {
        let id = pageIDs[index]
        if let page = pages[id] {
            return page
        }
        let page = HomeTimelinePageViewController(id: id, rootView: rootViews[id] ?? AnyView(EmptyView()))
        page.onLayout = { [weak self, weak page] in
            guard let self, let page, page.id == self.selectedPageID else { return }
            self.updateContentScrollView(force: false)
        }
        pages[id] = page
        return page
    }

    private func index(of viewController: UIViewController) -> Int? {
        guard let page = viewController as? HomeTimelinePageViewController else { return nil }
        return pageIDs.firstIndex(of: page.id)
    }

    private func updatePageScrollEnabled() {
        pageScrollView?.isScrollEnabled = pageIDs.count > 1
    }

    /// Tab reselection, tab bar minimization and scroll edge effects use the content scroll view,
    /// whose default lookup would find the pager. Name the visible timeline up to the navigation stack.
    private func updateContentScrollView(force: Bool) {
        guard isViewLoaded, view.window != nil else { return }
        let scrollView = selectedPageID.flatMap { pages[$0] }?.timelineScrollView
        guard force || scrollView !== appliedContentScrollView else { return }
        var owners: [WeakViewController] = []
        var controller: UIViewController? = self
        while let current = controller,
              !(current is UINavigationController),
              !(current is UITabBarController) {
            current.setContentScrollView(scrollView, for: .top)
            current.setContentScrollView(scrollView, for: .bottom)
            owners.append(WeakViewController(controller: current))
            controller = current.parent
        }
        contentScrollViewOwners = owners
        appliedContentScrollView = scrollView
    }
}

private struct WeakViewController {
    weak var controller: UIViewController?
}

private final class HomeTimelinePageViewController: UIHostingController<AnyView> {
    let id: String
    var onLayout: (() -> Void)?

    init(id: String, rootView: AnyView) {
        self.id = id
        super.init(rootView: rootView)
    }

    @available(*, unavailable)
    required init?(coder aDecoder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .clear
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        onLayout?()
    }

    /// The page's timeline (list or gallery), found breadth first so a nested media carousel is never chosen.
    var timelineScrollView: UIScrollView? {
        guard isViewLoaded else { return nil }
        var queue: [UIView] = [view]
        var index = 0
        while index < queue.count {
            let current = queue[index]
            index += 1
            if let timeline = current as? TimelineCollectionView {
                return timeline
            }
            queue.append(contentsOf: current.subviews)
        }
        return nil
    }
}
